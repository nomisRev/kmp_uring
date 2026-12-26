package uring.http

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import uring.NativeMemory
import uring.Server
import uring.UringConfig
import uring.copyFromNative
import uring.copyToNative
import uring.getByte

private const val PORT = 18183
private val PLAINTEXT = "/plaintext".encodeToByteArray()
private val SLOW = "/slow".encodeToByteArray()
private val FAST = "/fast".encodeToByteArray()
private val LARGE = "/large".encodeToByteArray()
private val FAIL = "/fail".encodeToByteArray()
private val HANG = "/hang".encodeToByteArray()
private val STUBBORN = "/stubborn".encodeToByteArray()
private val TIMEOUT = "/timeout".encodeToByteArray()
private val COMPLETION = "/completion".encodeToByteArray()
private val ECHO = "/echo".encodeToByteArray()
private val COUNT = "/count".encodeToByteArray()
private val TEXT = "text/plain".encodeToByteArray()
private val HELLO = "Hello, World!".encodeToByteArray()
private val BODY = ByteArray(200_000) { (it % 251).toByte() }
private val STREAM = "/stream".encodeToByteArray()
private val TRAILERS = "/trailers".encodeToByteArray()
private val STREAM_LARGE = "/stream-large".encodeToByteArray()
private val STREAM_LENGTH = "/stream-length".encodeToByteArray()
private val STREAM_FAIL = "/stream-fail".encodeToByteArray()
private val OWN = "/own".encodeToByteArray()
private val NO_CONTENT = "/204".encodeToByteArray()
private val LATE_BODY = "/late-body".encodeToByteArray()
private val HUGE = "/huge".encodeToByteArray()
private val HUGE_BODY = ByteArray(6 shl 20) { (it % 251).toByte() }
private val ANNOUNCE = HttpFields().add("trailer".encodeToByteArray(), "x-sum".encodeToByteArray())
private val OWN_FIELDS = HttpFields().add("cache-control".encodeToByteArray(), "no-store".encodeToByteArray())
    .add("x-a".encodeToByteArray(), "b".encodeToByteArray())

private const val DATA = 0
private const val HEADERS = 1
private const val RST_STREAM = 3
private const val SETTINGS = 4
private const val PING = 6
private const val GOAWAY = 7
private const val WINDOW_UPDATE = 8
private const val CONTINUATION = 9
private const val END_STREAM = 1
private const val END_HEADERS = 4
private const val PADDED = 8

// What h2spec does not cover: streams that run at once, a body that waits for the windows, failures, resets, stopping,
// HEAD, and frames split anywhere. Run by scripts/check-uring.sh.
fun main() {
    hpack()
    huffman()
    val hangCancelled = CountDownLatch(1)
    val streamCancelled = CountDownLatch(1)
    val lateBodies = LinkedBlockingQueue<Long>()
    val jobsCompleted = CountDownLatch(1)
    val server = Server(UringConfig(port = PORT, threads = 1)) {
        it.serveHttp { request, response ->
            when {
                request.pathEquals(PLAINTEXT) -> response.respond(200, TEXT, HELLO)
                request.pathEquals(SLOW) -> {
                    delay(500)
                    response.respond(200, null, "slow".encodeToByteArray())
                }
                request.pathEquals(FAST) -> response.respond(200, null, "fast".encodeToByteArray())
                request.pathEquals(LARGE) -> response.respond(200, null, BODY)
                request.pathEquals(FAIL) -> error("a failing HTTP/2 handler")
                request.pathEquals(STUBBORN) -> withContext(NonCancellable) { delay(400) }
                request.pathEquals(TIMEOUT) -> withTimeout(50) { awaitCancellation() }
                request.pathEquals(COMPLETION) -> {
                    currentCoroutineContext().job.invokeOnCompletion { if (it == null) jobsCompleted.countDown() }
                    response.respond(200, TEXT, HELLO)
                }
                request.pathEquals(ECHO) -> response.respond(200, null, request.readBody())
                request.pathEquals(COUNT) -> {
                    var length = 0L
                    var sum = 0L
                    while (request.receiveBody()) {
                        for (i in 0 until request.bodyLength) sum += getByte(request.bodyAddress + i)
                        length += request.bodyLength
                    }
                    response.respond(200, null, "$length $sum".encodeToByteArray())
                }
                request.pathEquals(STREAM) -> response.stream(200, TEXT) { body ->
                    for (part in listOf("hello", " ", "world", "")) body.write(part.encodeToByteArray())
                }
                request.pathEquals(TRAILERS) -> response.stream(200, null, headers = ANNOUNCE) { body ->
                    body.write("abc".encodeToByteArray())
                    body.trailers(HttpFields().add("x-sum".encodeToByteArray(), "3".encodeToByteArray()))
                }
                request.pathEquals(STREAM_LARGE) -> try {
                    response.stream(200, null) { body -> body.write(BODY) }
                } finally {
                    if (currentCoroutineContext().job.isCancelled) streamCancelled.countDown()
                }
                request.pathEquals(STREAM_LENGTH) -> response.stream(200, null, contentLength = 6) { body ->
                    body.write("abc".encodeToByteArray())
                    body.write("def".encodeToByteArray())
                }
                request.pathEquals(STREAM_FAIL) -> response.stream(200, null) { body ->
                    body.write("abc".encodeToByteArray())
                    throw HttpException(500, "failed after the head")
                }
                request.pathEquals(OWN) -> response.respond(200, null, HELLO, OWN_FIELDS)
                request.pathEquals(NO_CONTENT) -> response.respond(204, null, ByteArray(0))
                request.pathEquals(LATE_BODY) -> {
                    response.respond(200, null, HELLO)
                    var length = 0L
                    while (request.receiveBody()) length += request.bodyLength
                    lateBodies.add(length)
                }
                request.pathEquals(HANG) -> try {
                    awaitCancellation()
                } finally {
                    hangCancelled.countDown()
                }
                else -> response.respond(404, null, ByteArray(0))
            }
        }
    }.started()
    streamsRunAtOnce()
    fieldsChecked()
    largeBodyWaitsForWindows()
    handlerFailureResetsItsStream()
    resetCancelsHandler(hangCancelled)
    handlerJobs(jobsCompleted)
    resetHandlersCount()
    bodies()
    framesSplitAnywhere()
    headHasNoContent()
    manyStreams()
    streamIdsToTheirEnd()
    streamedResponses(streamCancelled)
    backlogHoldsResponses()
    bodyAfterResponse(lateBodies)
    framesAfterServerReset()
    check(runBlocking { server.stop(5.seconds) })
    stopEndsWithGoAway()
    endWaitsForHandlers()
    secondGoAwayKeepsLastStream()
    idleEndsWithGoAway()
    windowsGrow()
    println("HTTP/2 checks passed")
}

// RFC 7541, Appendix C.3 and C.4: three requests whose blocks share the dynamic table, without and with Huffman.
private fun hpack() {
    for (blocks in listOf(
        listOf(
            "828684410f7777772e6578616d706c652e636f6d",
            "828684be58086e6f2d6361636865",
            "828785bf400a637573746f6d2d6b65790c637573746f6d2d76616c7565",
        ),
        listOf(
            "828684418cf1e3c2e5f23a6ba0ab90f4ff",
            "828684be5886a8eb10649cbf",
            "828785bf408825a849e95ba97d7f8925a849e95bb8e8b4bf",
        ),
    )) {
        val decoder = HpackDecoder()
        val expected = listOf(
            ":method: GET, :scheme: http, :path: /, :authority: www.example.com" to 57,
            ":method: GET, :scheme: http, :path: /, :authority: www.example.com, cache-control: no-cache" to 110,
            ":method: GET, :scheme: https, :path: /index.html, :authority: www.example.com, custom-key: custom-value" to 164,
        )
        for ((block, fieldsAndSize) in blocks.zip(expected)) {
            check(decode(decoder, block) == fieldsAndSize.first) { "$block: ${decode(HpackDecoder(), block)}" }
            check(decoder.tableSize == fieldsAndSize.second)
        }
        // A size update empties the table, so what was its newest entry is gone.
        check(decode(decoder, "20be") == null && decoder.tableSize == 0)
    }
    check(decode(HpackDecoder(), "bd") == "www-authenticate: ")
    check(decode(HpackDecoder(), "01811f") == ":authority: a")
    for (invalid in listOf(
        "80", // index 0
        "be", // beyond an empty dynamic table
        "8220", // a size update after a field
        "3fe21f", // a size update above SETTINGS_HEADER_TABLE_SIZE
        "0184ffffffff", // EOS in a Huffman string
        "01821fff", // more than 7 bits of padding
        "018118", // padding that is not the start of EOS
        "0185616263", // a string longer than the block
    )) check(decode(HpackDecoder(), invalid) == null) { invalid }
}

// The Huffman decoder, a byte at a time, against the walk of the code's tree a bit at a time that it replaced: on each
// symbol and EOS; on each byte after each node of the tree the decoder can be at when a byte starts, which covers each
// entry of its table; on random text, which must decode to itself; and on random bytes and broken codes, which the
// two must decode alike or refuse alike.
private fun huffman() {
    val lengths = HUFFMAN_LENGTHS
    val codes = LongArray(257)
    // The tree as huffmanDecode had it, with the bits that lead to each node, and how many.
    val tree = IntArray(2 * 256)
    val paths = LongArray(256)
    val depths = IntArray(256)
    var code = 0L
    var length = 0
    var nodes = 1
    for (symbol in (0..256).sortedWith(compareBy({ lengths[it] }, { it }))) {
        code = code shl (lengths[symbol] - length)
        length = lengths[symbol]
        codes[symbol] = code
        var node = 0
        for (bit in length - 1 downTo 1) {
            val child = 2 * node + ((code ushr bit) and 1).toInt()
            if (tree[child] == 0) {
                tree[child] = nodes++
                paths[tree[child]] = code ushr bit
                depths[tree[child]] = length - bit
            }
            node = tree[child]
        }
        tree[2 * node + (code and 1).toInt()] = -symbol - 1
        code++
    }
    check(nodes == 256 && tree.all { it != 0 })

    fun reference(src: ByteArray): ByteArray? {
        val dst = ByteArray(src.size * 8 / 5 + 1)
        var n = 0
        var node = 0
        var bits = 0
        var ones = true
        for (b in src) {
            for (shift in 7 downTo 0) {
                val bit = (b.toInt() ushr shift) and 1
                val next = tree[2 * node + bit]
                if (next < 0) {
                    if (next == -256 - 1) return null
                    dst[n++] = (-next - 1).toByte()
                    node = 0
                    bits = 0
                    ones = true
                } else {
                    node = next
                    bits++
                    if (bit == 0) ones = false
                }
            }
        }
        return if (bits <= 7 && ones) dst.copyOf(n) else null
    }

    val address = NativeMemory.allocate(4096)
    fun ours(src: ByteArray): ByteArray? {
        copyToNative(src, 0, address, src.size)
        val dst = ByteArray(src.size * 8 / 5 + 1)
        val n = huffmanDecode(address, src.size, dst)
        return if (n < 0) null else dst.copyOf(n)
    }

    fun hex(bytes: ByteArray?) = bytes?.joinToString("") { "%02x".format(it) }
    var compared = 0
    fun same(src: ByteArray): ByteArray? {
        val decoded = ours(src)
        check(decoded contentEquals reference(src)) { "${hex(src)}: ${hex(decoded)}, the tree's ${hex(reference(src))}" }
        compared++
        return decoded
    }

    class Bits {
        val out = ByteArrayOutputStream()
        var byte = 0
        var count = 0
        fun put(value: Long, n: Int) {
            for (i in n - 1 downTo 0) {
                byte = (byte shl 1) or ((value ushr i) and 1).toInt()
                if (++count == 8) {
                    out.write(byte)
                    byte = 0
                    count = 0
                }
            }
        }
        // Pads with the start of EOS (5.2).
        fun bytes(): ByteArray {
            if (count > 0) put((1L shl (8 - count)) - 1, 8 - count)
            return out.toByteArray()
        }
    }
    fun encode(text: ByteArray) =
        Bits().apply { for (b in text) put(codes[b.toInt() and 0xFF], lengths[b.toInt() and 0xFF]) }.bytes()

    try {
        for (symbol in 0 until 256) {
            val text = byteArrayOf(symbol.toByte())
            check(same(encode(text)) contentEquals text) { "symbol $symbol" }
        }
        check(same(Bits().apply { put(codes[256], 30) }.bytes()) == null) { "EOS" }

        // Five bits of '0' a time bring a node's bits to the start of a byte.
        val random = Random(7541)
        for (node in 0 until 256) {
            for (byte in 0 until 256) {
                for (tail in 0..1) {
                    val bits = Bits()
                    repeat(5 * ((8 - depths[node] % 8) % 8) % 8) { bits.put(codes['0'.code], 5) }
                    bits.put(paths[node], depths[node])
                    check(bits.count == 0)
                    bits.put(byte.toLong(), 8)
                    if (tail == 1) bits.put(random.nextInt(256).toLong(), 8)
                    same(bits.bytes())
                }
            }
        }

        val alphabets = listOf(
            ByteArray(256) { it.toByte() },
            ByteArray(95) { (it + 32).toByte() },
            "abcdefghijklmnopqrstuvwxyz0123456789-_./:=?&%".encodeToByteArray(),
            byteArrayOf(0, 10, 13, 127, -1, -128),
        )
        repeat(20_000) {
            val alphabet = alphabets[it % alphabets.size]
            val text = ByteArray(random.nextInt(200)) { alphabet[random.nextInt(alphabet.size)] }
            val encoded = encode(text)
            check(same(encoded) contentEquals text) { "${hex(text)} from ${hex(encoded)}" }
            if (encoded.isEmpty()) return@repeat
            // Broken: a bit flipped, a byte short, a byte of padding more, or a last byte at random.
            val bit = random.nextInt(8 * encoded.size)
            same(encoded.copyOf().also { e -> e[bit / 8] = (e[bit / 8].toInt() xor (0x80 ushr (bit % 8))).toByte() })
            same(encoded.copyOf(encoded.size - 1))
            same(encoded + (-1).toByte())
            same(encoded.copyOf().also { e -> e[e.size - 1] = random.nextInt(256).toByte() })
        }
        repeat(100_000) { same(random.nextBytes(random.nextInt(41))) }
        for (a in 0 until 256) {
            same(byteArrayOf(a.toByte()))
            for (b in 0 until 256) same(byteArrayOf(a.toByte(), b.toByte()))
        }
    } finally {
        NativeMemory.free(address, 4096)
    }
    println("Huffman: $compared strings decode as the tree does")
}

private fun decode(decoder: HpackDecoder, hex: String): String? {
    val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val address = NativeMemory.allocate(4096)
    val fields = HeaderList()
    try {
        copyToNative(bytes, 0, address, bytes.size)
        if (!decoder.decode(address, bytes.size, fields)) return null
        return (0 until fields.count).joinToString(", ") {
            "${text(fields.base + fields.nameStart(it), fields.nameLength(it))}: " +
                text(fields.base + fields.valueStart(it), fields.valueLength(it))
        }
    } finally {
        fields.free()
        NativeMemory.free(address, 4096)
    }
}

private fun text(address: Long, length: Int) = ByteArray(length).also { copyFromNative(address, it, 0, length) }.decodeToString()

// A handler that waits does not hold up the stream behind it.
private fun streamsRunAtOnce() = H2().use { c ->
    val start = System.nanoTime()
    c.request(1, "/slow")
    c.request(3, "/fast")
    val done = c.responses(1, 3)
    check(done.map { it.first } == listOf(3, 1)) { "completed in the order ${done.map { it.first }}" }
    check(done[0].second.text == "fast" && done[1].second.text == "slow")
    check(done[0].second.at - start < 400_000_000) { "the fast stream waited for the slow one" }
}

// The server sends what the windows allow, 64 KiB, and the rest after WINDOW_UPDATE frames.
private fun largeBodyWaitsForWindows() = H2().use { c ->
    c.request(1, "/large")
    var received = 0
    while (received < 65535) {
        val f = c.next()
        if (f.type == DATA) {
            check(f.stream == 1 && f.payload.size <= 16384)
            received += f.payload.size
        }
    }
    check(received == 65535)
    c.socket.soTimeout = 300
    check(runCatching { c.next() }.exceptionOrNull() is SocketTimeoutException) { "data beyond the window" }
    c.socket.soTimeout = 5000
    c.windowUpdate(0, BODY.size)
    c.windowUpdate(1, BODY.size)
    val rest = c.responses(1).single().second
    check(received + rest.body.size() == BODY.size)
    check(rest.body.toByteArray().contentEquals(BODY.copyOfRange(received, BODY.size)))
}

// A field that 8.2.1 or 8.2.2 makes malformed resets its stream with PROTOCOL_ERROR, a pseudo-header field's too; fields
// that come close are served.
private fun fieldsChecked() = H2().use { c ->
    var id = 1
    for (malformed in listOf(
        "x-a" to "a\u0000b", "x-a" to "a\rb", "x-a" to "a\nb", "x-a" to " a", "x-a" to "a ", "x-a" to "\ta", "x-a" to "a\t",
        "x-a" to " ", "X-a" to "b", "x a" to "b", "x:a" to "b", "x\u007fa" to "b", "x\u0001a" to "b", "" to "b",
        "connection" to "close", "upgrade" to "h2c", "te" to "gzip", ":path" to "/plaintext ",
    )) {
        val path = if (malformed.first == ":path") malformed.second else "/plaintext"
        c.request(id, path, extra = if (malformed.first == ":path") emptyList() else listOf(malformed))
        val answer = c.statusAndReset(id)
        check(answer == "0 1") { "$malformed: $answer" }
        id += 2
    }
    for (served in listOf(
        "x-a" to "", "x-a" to "a b", "x-a" to "a\tb", "x-a" to "!~\u007f", "te" to "trailers", "x-0_9.a!#$%&'*+^`|~" to "b",
    )) {
        c.request(id, "/plaintext", extra = listOf(served))
        check(c.responses(id).single().second.status == 200) { "$served" }
        id += 2
    }
    // The same from the tables: fields that enter the dynamic table (6.2.1) and come back by index (6.1), and a name from
    // either table with a value of its own.
    fun literal(first: Int, name: String, value: String) = byteArrayOf(first.toByte(), name.length.toByte()) +
        name.encodeToByteArray() + byteArrayOf(value.length.toByte()) + value.encodeToByteArray()
    fun nameIndexed(first: ByteArray, value: String) = first + byteArrayOf(value.length.toByte()) + value.encodeToByteArray()
    for ((field, served) in listOf(
        literal(0x40, "x-a", "a ") to false,
        byteArrayOf(0xBE.toByte()) to false, // x-a: "a "
        literal(0x40, "X-b", "b") to false,
        byteArrayOf(0xBE.toByte()) to false, // X-b: b
        literal(0x40, "x-c", "c") to true,
        byteArrayOf(0xBE.toByte()) to true, // x-c: c
        byteArrayOf(0xC0.toByte()) to false, // x-a: "a ", the third newest
        nameIndexed(byteArrayOf(0x0F, 43), " x") to false, // user-agent, static entry 58
        nameIndexed(byteArrayOf(0x0F, 43), "x") to true,
        nameIndexed(byteArrayOf(0x7F, 0), "v") to false, // X-b, entry 63, with incremental indexing
        byteArrayOf(0xBE.toByte()) to false, // X-b: v
        nameIndexed(byteArrayOf(0x7F, 0), "v") to true, // x-c, entry 63 now
        byteArrayOf(0xBE.toByte()) to true, // x-c: v
    )) {
        c.frame(HEADERS, END_HEADERS or END_STREAM, id, requestBlock("GET", "/plaintext", emptyList()) + field)
        if (served) {
            check(c.responses(id).single().second.status == 200) { "stream $id" }
        } else {
            val answer = c.statusAndReset(id)
            check(answer == "0 1") { "stream $id: $answer" }
        }
        id += 2
    }
}

// A handler that throws resets its stream only, and is reported like a failed connection.
private fun handlerFailureResetsItsStream() = H2().use { c ->
    val err = System.err
    val captured = ByteArrayOutputStream()
    System.setErr(PrintStream(captured, true))
    try {
        c.request(1, "/fail")
        check(c.responses(1).single().second.reset == 2) // INTERNAL_ERROR
    } finally {
        System.setErr(err)
    }
    check(captured.toString().contains("a failing HTTP/2 handler")) { captured.toString() }
    c.request(3, "/plaintext")
    check(c.responses(3).single().second.text == "Hello, World!")
}

// RST_STREAM from the client cancels the stream's handler.
private fun resetCancelsHandler(cancelled: CountDownLatch) = H2().use { c ->
    c.request(1, "/hang")
    Thread.sleep(100)
    check(cancelled.count == 1L)
    c.frame(RST_STREAM, 0, 1, int32(8)) // CANCEL
    check(cancelled.await(2, TimeUnit.SECONDS)) { "the handler of a reset stream runs on" }
    c.request(3, "/plaintext")
    check(c.responses(3).single().second.status == 200)
}

// Each handler has a Job of its own, which completes when the handler returns, and in which withTimeout cancels: a
// timeout the handler does not catch resets its stream with CANCEL, and the connection goes on.
private fun handlerJobs(completed: CountDownLatch) = H2().use { c ->
    c.request(1, "/completion")
    check(c.responses(1).single().second.text == "Hello, World!")
    check(completed.await(2, TimeUnit.SECONDS)) { "the Job of a handler that returned did not complete" }
    c.request(3, "/timeout")
    check(c.responses(3).single().second.reset == 8) // CANCEL
    c.request(5, "/plaintext")
    check(c.responses(5).single().second.text == "Hello, World!")
}

// A handler that runs on after a reset holds its place among the 100 streams, so that resets cannot pile them up
// (CVE-2023-44487). A stream above the limit is refused, and served once the handlers have ended.
private fun resetHandlersCount() = H2().use { c ->
    val batch = ByteArrayOutputStream()
    for (i in 0 until 100) {
        batch.write(frameBytes(HEADERS, END_STREAM or END_HEADERS, 2 * i + 1, requestBlock("GET", "/stubborn", emptyList())))
        batch.write(frameBytes(RST_STREAM, 0, 2 * i + 1, int32(8)))
    }
    c.out.write(batch.toByteArray())
    c.request(201, "/plaintext")
    check(c.responses(201).single().second.reset == 7) // REFUSED_STREAM
    Thread.sleep(600)
    c.request(203, "/plaintext")
    check(c.responses(203).single().second.text == "Hello, World!")
}

// Bodies as DATA brings them, padded too, and past the windows, which open again as the handler reads. The limit,
// with content-length and without; a body the handler leaves: dropped while small, cut short with RST_STREAM NO_ERROR
// when larger (8.1); a handler that does not read, which holds back no other stream; and a client that sends past a
// stream's window (6.9.1).
private fun bodies() {
    H2().use { c ->
        c.request(1, "/echo", method = "POST", end = false)
        c.frame(DATA, 0, 1, "hello ".encodeToByteArray())
        c.frame(DATA, PADDED, 1, byteArrayOf(3) + "wor".encodeToByteArray() + ByteArray(3))
        c.frame(DATA, END_STREAM, 1, "ld".encodeToByteArray())
        val echoed = c.responses(1).single().second
        check(echoed.status == 200 && echoed.text == "hello world") { "${echoed.status} ${echoed.text}" }
        // The limit, 1 MiB, with content-length and without, on one connection.
        val size = 1 shl 20
        val sum = (0 until size).sumOf { (it % 251).toByte().toLong() }
        for ((id, length) in listOf(3 to listOf("content-length" to "$size"), 5 to emptyList())) {
            c.request(id, "/count", method = "POST", end = false, extra = length)
            check(c.upload(id, size).isEmpty())
            val counted = c.responses(id).single().second
            check(counted.status == 200 && counted.text == "$size $sum") { "${counted.status} ${counted.text}" }
        }
        // Above it: refused before the handler, or once the handler has read that far.
        c.request(7, "/count", method = "POST", end = false, extra = listOf("content-length" to "${size + 1}"))
        check(c.statusAndReset(7) == "413 0") { "content-length above the limit" }
        // The body goes on: the client is asked to stop. Had it ended, the 413 would have ended the stream.
        c.request(9, "/count", method = "POST", end = false)
        check(c.statusAndReset(9, c.upload(9, size + 1, end = false)) == "413 0") { "a body above the limit" }
    }
    H2().use { c ->
        // A small body the handler leaves: the stream ends as the client meant, and the windows open for it.
        c.request(1, "/plaintext", method = "POST", end = false, extra = listOf("content-length" to "10"))
        check(c.responses(1).single().second.status == 200)
        val window = c.connectionWindow
        c.frame(DATA, END_STREAM, 1, ByteArray(10))
        c.connectionWindow -= 10
        c.frame(PING, 0, 0, ByteArray(8))
        while (true) {
            val f = c.next()
            check(f.type != RST_STREAM) { "a small body left was cut short" }
            if (f.type == PING && f.flags == 1) break
        }
        check(c.connectionWindow == window) { "credit ${c.connectionWindow - window + 10}" }
        // A larger one, said by content-length or sent, is cut short.
        c.request(3, "/plaintext", method = "POST", end = false, extra = listOf("content-length" to "100000"))
        check(c.statusAndReset(3) == "200 0") { "a larger body left" }
        c.request(5, "/plaintext", method = "POST", end = false)
        check(c.responses(5).single().second.status == 200)
        check(c.statusAndReset(5, c.upload(5, 100_000)) == "0 0") { "a body sent on" }
        c.request(7, "/plaintext")
        check(c.responses(7).single().second.text == "Hello, World!")
    }
    H2().use { c ->
        // A handler that does not read for a while takes the whole of its stream's window, and no more.
        c.request(1, "/slow", method = "POST", end = false)
        check(c.upload(1, 65535, end = false).isEmpty())
        c.request(3, "/count", method = "POST", end = false)
        check(c.upload(3, 300_000).isEmpty()) { "an upload held back by a stream whose handler does not read" }
        // Stream 3's answer comes first.
        val (counted, slow) = c.responses(3, 1).also { r -> check(r.map { it.first } == listOf(3, 1)) { "held back" } }
        check(counted.second.text.startsWith("300000 ") && slow.second.text == "slow") { counted.second.text }
        // A byte past the stream's window: the stream ends, the connection serves on.
        c.request(5, "/slow", method = "POST", end = false)
        check(c.upload(5, 65535, end = false).isEmpty())
        c.frame(DATA, 0, 5, ByteArray(1))
        check(c.statusAndReset(5) == "0 3") { "past the window" } // FLOW_CONTROL_ERROR
        c.request(7, "/plaintext")
        check(c.responses(7).single().second.text == "Hello, World!")
    }
}

// A window that holds a body back grows, as a PING shows it, while its handler reads all there is (6.9.2): up to its limit
// of 16 MiB, within the connection's 16 MiB of growth in all, and again on later streams once the connection has taken
// back what the ones before grew by. One whose handler does not read stays as it was, as does one whose client does not
// answer the PING.
private fun windowsGrow() {
    val server = Server(UringConfig(port = PORT, threads = 1)) {
        it.serveHttp(maxRequestBody = Long.MAX_VALUE) { request, response ->
            var length = 0L
            var sum = 0L
            if (request.pathEquals(SLOW)) delay(500) else while (request.receiveBody()) {
                for (i in 0 until request.bodyLength) sum += getByte(request.bodyAddress + i)
                length += request.bodyLength
            }
            response.respond(200, null, "$length $sum".encodeToByteArray())
        }
    }.started()
    val size = 32 shl 20
    val sum = (0 until size).sumOf { (it % 251).toByte().toLong() }
    H2().use { c ->
        for (id in listOf(1, 3, 5)) {
            c.request(id, "/count", method = "POST", end = false)
            check(c.upload(id, size).isEmpty())
            val counted = c.responses(id).single().second
            check(counted.text == "$size $sum") { counted.text }
            check(c.uploadWindow in (1L shl 20)..(1L shl 24) - 1) { "stream $id's window grew to ${c.uploadWindow}" }
        }
        check(c.maxConnectionWindow <= 100 * 65535L + (1L shl 24)) { "the connection's window: ${c.maxConnectionWindow}" }
        // A handler that does not read for a while: its window stays as it was.
        c.request(7, "/slow", method = "POST", end = false)
        check(c.upload(7, 65535, end = false).isEmpty())
        c.frame(DATA, 0, 7, ByteArray(1))
        check(c.statusAndReset(7) == "0 3") { "past the window of a handler that does not read" }
    }
    H2(ackPings = false).use { c ->
        c.request(1, "/count", method = "POST", end = false)
        check(c.upload(1, 4 shl 20).isEmpty())
        check(c.responses(1).single().second.text.startsWith("${4 shl 20} "))
        check(c.uploadWindow == 65535L) { "without answers to PING, the window grew to ${c.uploadWindow}" }
    }
    check(runBlocking { server.stop(5.seconds) })
}

// A frame split across reads, even its header, and a header block split across CONTINUATION frames.
private fun framesSplitAnywhere() = H2(handshake = false).use { c ->
    val bytes = ByteArrayOutputStream()
    bytes.write(PREFACE)
    bytes.write(frameBytes(SETTINGS, 0, 0, ByteArray(0)))
    val block = requestBlock("GET", "/plaintext", emptyList())
    bytes.write(frameBytes(HEADERS, END_STREAM, 1, block.copyOfRange(0, 5)))
    bytes.write(frameBytes(CONTINUATION, 0, 1, block.copyOfRange(5, 9)))
    bytes.write(frameBytes(CONTINUATION, END_HEADERS, 1, block.copyOfRange(9, block.size)))
    for (b in bytes.toByteArray()) {
        c.out.write(b.toInt())
        c.out.flush()
        Thread.sleep(1)
    }
    check(c.responses(1).single().second.text == "Hello, World!")
    // The first byte of the preface could start an HTTP/1.1 request as well.
    Socket("127.0.0.1", PORT).use { s ->
        s.soTimeout = 5000
        s.tcpNoDelay = true
        s.getOutputStream().write("P".toByteArray())
        Thread.sleep(50)
        s.getOutputStream().write("UT /plaintext HTTP/1.1\r\nHost: a\r\nConnection: close\r\n\r\n".toByteArray())
        val text = String(s.getInputStream().readAllBytes())
        check(text.startsWith("HTTP/1.1 200 OK\r\nDate: ") && text.endsWith("Hello, World!")) { text }
    }
}

// HEAD is answered with the length of the content, but without it: on HTTP/2, and on HTTP/1.1 where the next
// response on the connection depends on it.
private fun headHasNoContent() {
    H2().use { c ->
        c.request(1, "/plaintext", method = "HEAD")
        val (_, response) = c.responses(1).single()
        check(response.status == 200 && response.headers["content-length"] == "13" && response.body.size() == 0)
        check("Date: ${response.headers["date"]}\r\n".dated() == DATE) { response.headers }
    }
    Socket("127.0.0.1", PORT).use { s ->
        s.soTimeout = 5000
        s.getOutputStream().write("HEAD /plaintext HTTP/1.1\r\nHost: a\r\n\r\nGET /plaintext HTTP/1.1\r\nHost: a\r\nConnection: close\r\n\r\n".toByteArray())
        val text = String(s.getInputStream().readAllBytes()).dated()
        val expected = "HTTP/1.1 200 OK\r\n${DATE}Content-Type: text/plain\r\nContent-Length: 13\r\n\r\n" +
            "HTTP/1.1 200 OK\r\n${DATE}Content-Type: text/plain\r\nConnection: close\r\nContent-Length: 13\r\n\r\nHello, World!"
        check(text == expected) { text }
    }
}

// Streamed responses: DATA as the handler writes it and the windows let it, then END_STREAM on an empty DATA frame or
// on the HEADERS of the trailers. A reset cancels a handler that waits for a window, and a handler that fails after
// its head resets its stream. The fields of the response's own, and none in a 204.
private fun streamedResponses(cancelled: CountDownLatch) {
    H2().use { c ->
        c.request(1, "/stream")
        val (_, r) = c.responses(1).single()
        check(r.status == 200 && r.text == "hello world" && r.headers["content-type"] == "text/plain") { r.headers }
        check("content-length" !in r.headers && r.reset == -1 && r.dataFrames == listOf(5, 1, 5, 0)) { r.dataFrames }

        c.request(3, "/trailers")
        val (_, t) = c.responses(3).single()
        check(t.text == "abc" && t.headers["trailer"] == "x-sum" && t.trailers == mapOf("x-sum" to "3")) { t.trailers }
        check(t.dataFrames == listOf(3)) { t.dataFrames }

        c.request(5, "/stream-length")
        val (_, l) = c.responses(5).single()
        check(l.text == "abcdef" && l.headers["content-length"] == "6")

        c.request(7, "/stream", method = "HEAD")
        val (_, h) = c.responses(7).single()
        check(h.status == 200 && h.body.size() == 0 && h.dataFrames.isEmpty() && "content-length" !in h.headers)

        c.request(9, "/stream-fail")
        val (_, f) = c.responses(9).single()
        check(f.text == "abc" && f.reset == 2) { "${f.text} ${f.reset}" } // INTERNAL_ERROR

        c.request(11, "/own")
        val (_, o) = c.responses(11).single()
        check(o.headers["cache-control"] == "no-store" && o.headers["x-a"] == "b" && o.headers["content-length"] == "13")

        c.request(13, "/204")
        val (_, n) = c.responses(13).single()
        check(n.status == 204 && "content-length" !in n.headers && n.body.size() == 0) { n.headers }
    }
    // The body waits for the windows, as one written whole does.
    H2().use { c ->
        c.request(1, "/stream-large")
        var received = 0
        while (received < 65535) {
            val f = c.next()
            if (f.type == DATA) received += f.payload.size
        }
        c.socket.soTimeout = 300
        check(runCatching { c.next() }.exceptionOrNull() is SocketTimeoutException) { "data beyond the window" }
        c.socket.soTimeout = 5000
        c.windowUpdate(0, BODY.size)
        c.windowUpdate(1, BODY.size)
        val rest = c.responses(1).single().second
        check(received + rest.body.size() == BODY.size)
        check(rest.body.toByteArray().contentEquals(BODY.copyOfRange(received, BODY.size)))
    }
    // A reset while the handler waits for a window cancels it, and the connection goes on.
    H2().use { c ->
        c.request(1, "/stream-large")
        var received = 0
        while (received < 65535) {
            val f = c.next()
            if (f.type == DATA) received += f.payload.size
        }
        check(cancelled.count == 1L)
        c.frame(RST_STREAM, 0, 1, int32(8)) // CANCEL
        check(cancelled.await(2, TimeUnit.SECONDS)) { "the handler of a reset stream waits on" }
        // Stream 1 took all of the connection's window.
        c.windowUpdate(0, 65535)
        c.request(3, "/plaintext")
        check(c.responses(3).single().second.text == "Hello, World!")
    }
}

// One connection serves stream after stream, and 50 that arrive in one write.
private fun manyStreams() = H2().use { c ->
    for (i in 0 until 1000) {
        val id = 2 * i + 1
        c.request(id, "/plaintext")
        check(c.responses(id).single().second.text == "Hello, World!")
    }
    val ids = (0 until 50).map { 2001 + 2 * it }
    val batch = ByteArrayOutputStream()
    for (id in ids) batch.write(frameBytes(HEADERS, END_STREAM or END_HEADERS, id, requestBlock("GET", "/plaintext", emptyList())))
    c.out.write(batch.toByteArray())
    c.out.flush()
    check(c.responses(*ids.toIntArray()).all { it.second.text == "Hello, World!" })
}

// Stream identifiers end at 2^31 - 1 (RFC 9113, 5.1.1): a client may start near there, and the last is answered. A
// lower one after it is a connection error (5.1.1), and the GOAWAY names the last.
private fun streamIdsToTheirEnd() = H2().use { c ->
    c.request(Int.MAX_VALUE - 2, "/plaintext")
    c.request(Int.MAX_VALUE, "/plaintext")
    check(c.responses(Int.MAX_VALUE - 2, Int.MAX_VALUE).all { it.second.status == 200 && it.second.text == "Hello, World!" })
    c.request(Int.MAX_VALUE - 4, "/plaintext")
    val f = c.next()
    check(f.type == GOAWAY && int32(f.payload) == Int.MAX_VALUE && int32(f.payload, 4) == 1) {
        "${f.type}: ${int32(f.payload)} with ${int32(f.payload, 4)}"
    }
    check(c.nextOrNull() == null)
}

// Stopping: a GOAWAY names the last stream, which is still answered; a stream after it is not. An idle connection
// ends at once.
private fun stopEndsWithGoAway() {
    val server = Server(UringConfig(port = PORT, threads = 1)) {
        it.serveHttp { request, response ->
            if (request.pathEquals(SLOW)) delay(500)
            response.respond(200, null, "ok".encodeToByteArray())
        }
    }.started()
    H2().use { idle ->
        H2().use { c ->
            c.request(1, "/slow")
            Thread.sleep(100)
            var stopped = false
            val stopper = thread { stopped = runBlocking { server.stop(5.seconds) } }
            val goAway = c.next()
            check(goAway.type == GOAWAY && int32(goAway.payload) == 1 && int32(goAway.payload, 4) == 0)
            c.request(3, "/plaintext")
            check(c.responses(1).single().second.text == "ok")
            // Nothing more than the PING by which the server learns of the end, and then the end itself.
            while (true) {
                val f = c.nextOrNull() ?: break
                check(f.type == PING) { "frame ${f.type} on stream ${f.stream}" }
            }
            stopper.join()
            check(stopped)
        }
        val goAway = idle.next()
        check(goAway.type == GOAWAY && int32(goAway.payload) == 0)
        check(idle.nextOrNull() == null)
    }
}

// A handler that runs on once its connection has ended, as a finally block can, holds the connection's end, and so
// the server's stop, until it returns; its request stays readable until then.
private fun endWaitsForHandlers() {
    val started = CountDownLatch(1)
    val lingered = AtomicBoolean(false)
    val server = Server(UringConfig(port = PORT, threads = 1)) {
        it.serveHttp { request, _ ->
            try {
                started.countDown()
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    delay(400)
                    lingered.set(request.pathEquals(HANG))
                }
            }
        }
    }.started()
    H2().use { c ->
        c.request(1, "/hang")
        check(started.await(2, TimeUnit.SECONDS))
    }
    Thread.sleep(100)
    check(runBlocking { server.stop(5.seconds) })
    check(lingered.get()) { "the server stopped while a handler of an ended connection ran on" }
}

// HttpTimeouts.idle: while no handler runs, the connection waits on the client, and a GOAWAY ends it after that long,
// counted from the last handler's end or the last DATA sent. A request left open, or a response whose window stays
// shut, does not hold it. The checks run at once.
private fun idleEndsWithGoAway() {
    val server = Server(UringConfig(port = PORT, threads = 1)) {
        it.serveHttp(HttpTimeouts(requestHead = 300.milliseconds, idle = 1.seconds, requestBody = 500.milliseconds)) { request, response ->
            when {
                request.pathEquals(ECHO) -> response.respond(200, null, request.readBody())
                request.pathEquals(SLOW) -> {
                    delay(1500)
                    response.respond(200, null, "slow".encodeToByteArray())
                }
                request.pathEquals(LARGE) -> response.respond(200, null, BODY)
                request.pathEquals(HUGE) -> response.respond(200, null, HUGE_BODY)
                else -> response.respond(200, TEXT, HELLO)
            }
        }
    }.started()
    // The GOAWAY, after which the connection ends: how long after [start] it came.
    fun H2.goAway(lastStream: Int, start: TimeSource.Monotonic.ValueTimeMark): Duration {
        while (true) {
            val f = next()
            if (f.type == GOAWAY) {
                check(int32(f.payload) == lastStream && int32(f.payload, 4) == 0) { "GOAWAY ${int32(f.payload)}" }
                break
            }
            check(f.type == WINDOW_UPDATE || f.type == PING) { "frame ${f.type} on stream ${f.stream}" }
        }
        val after = start.elapsedNow()
        check(nextOrNull() == null)
        return after
    }
    // Large responses are timed from what the server must have seen first: TCP may hold the end of one back for a
    // while (some 200 ms when it is a little larger than what the client's receive window has room for).
    fun Duration.idle(what: String) = check(this in 900.milliseconds..5.seconds) { "$what: GOAWAY after $this" }
    fun noGoAway(f: Frame) = check(f.type != GOAWAY) { "GOAWAY before the response" }
    val checks = listOf(
        {
            val start = TimeSource.Monotonic.markNow()
            H2().use { it.goAway(0, start).idle("no request") }
        },
        {
            H2().use { c ->
                for (id in 1..9 step 2) {
                    if (id > 1) Thread.sleep(500)
                    c.request(id, "/plaintext")
                    check(c.responses(id) { f -> noGoAway(f) }.single().second.text == "Hello, World!")
                }
                val start = TimeSource.Monotonic.markNow()
                c.goAway(9, start).idle("after requests")
            }
        },
        {
            H2().use { c ->
                c.request(1, "/slow")
                check(c.responses(1) { f -> noGoAway(f) }.single().second.text == "slow")
                c.goAway(1, TimeSource.Monotonic.markNow()).idle("after a slow handler")
            }
        },
        {
            H2().use { c ->
                // Answered at once, since the handler does not read the body, which never comes.
                c.request(1, "/plaintext", end = false)
                check(c.responses(1) { f -> noGoAway(f) }.single().second.status == 200)
                c.goAway(1, TimeSource.Monotonic.markNow()).idle("a request left open")
            }
        },
        {
            H2().use { c ->
                // HttpTimeouts.requestBody: a body that stops gets 408, and the stream is cut short.
                val start = TimeSource.Monotonic.markNow()
                c.request(1, "/echo", method = "POST", end = false)
                c.frame(DATA, 0, 1, "abc".encodeToByteArray())
                check(c.statusAndReset(1) == "408 0")
                val after = start.elapsedNow()
                check(after in 450.milliseconds..1500.milliseconds) { "408 after $after" }
                c.goAway(1, TimeSource.Monotonic.markNow()).idle("after a body that stopped")
            }
        },
        {
            H2().use { c ->
                val start = TimeSource.Monotonic.markNow()
                c.request(1, "/large")
                var received = 0
                while (received < 65535) c.next().let { if (it.type == DATA) received += it.payload.size }
                c.goAway(1, start).idle("a response whose window stays shut")
            }
        },
        {
            H2().use { c ->
                // Windows that open a frame at a time: the response takes longer than the timeout, and ends.
                c.request(1, "/large")
                val start = TimeSource.Monotonic.markNow()
                var opened = start
                var received = 0
                var window = 65535
                while (received < BODY.size) {
                    val f = c.next()
                    noGoAway(f)
                    if (f.type != DATA) continue
                    received += f.payload.size
                    if (received == window && received < BODY.size) {
                        Thread.sleep(300)
                        opened = TimeSource.Monotonic.markNow()
                        c.windowUpdate(0, 16384)
                        c.windowUpdate(1, 16384)
                        window += 16384
                    }
                }
                check(start.elapsedNow() > 2.seconds)
                c.goAway(1, opened).idle("after a slow response")
            }
        },
        {
            // A client that reads slowly through a small receive buffer: its window lets 4 MiB out at once, more than
            // the connection lets wait, which takes longer than the timeout to read. The server waits to read on
            // meanwhile, and sends the rest once it reads the WINDOW_UPDATE frames: DATA going out is not idle.
            H2(receiveBuffer = 65536).use { c ->
                c.frame(SETTINGS, 0, 0, byteArrayOf(0, 4) + int32(4 shl 20)) // SETTINGS_INITIAL_WINDOW_SIZE
                c.windowUpdate(0, 16 shl 20)
                val start = TimeSource.Monotonic.markNow()
                c.request(1, "/huge")
                val body = ByteArrayOutputStream()
                while (body.size() < HUGE_BODY.size) {
                    val f = c.next()
                    noGoAway(f)
                    if (f.type != DATA) continue
                    body.write(f.payload)
                    c.windowUpdate(1, f.payload.size)
                    if (body.size() < 4 shl 20) Thread.sleep(15)
                }
                check(start.elapsedNow() > 2.seconds)
                check(body.toByteArray().contentEquals(HUGE_BODY))
                c.goAway(1, TimeSource.Monotonic.markNow())
            }
        },
    )
    val failures = AtomicReference<Throwable>()
    checks.map { thread { runCatching(it).onFailure { failures.compareAndSet(null, it) } } }.forEach { it.join() }
    failures.get()?.let { throw it }
    check(runBlocking { server.stop(5.seconds) })
}

// A client that opens large windows and asks for many large responses in one chunk: the server lets no more output
// wait than its backlog, and the streams beyond it wait among the 100 it takes, so that the rest are refused. Each
// response it takes comes whole as the client reads.
private fun backlogHoldsResponses() = H2().use { c ->
    c.frame(SETTINGS, 0, 0, byteArrayOf(0, 4) + int32(Int.MAX_VALUE)) // SETTINGS_INITIAL_WINDOW_SIZE
    c.windowUpdate(0, Int.MAX_VALUE - 65535)
    // :method GET and :scheme http from the static table; :path /large and :authority a added to the dynamic one by
    // the first request, and taken from it by the others: 13 bytes each, so that all come in one chunk.
    val first = byteArrayOf(0x82.toByte(), 0x86.toByte(), 0x44, 6) + "/large".encodeToByteArray() + byteArrayOf(0x41, 1, 'a'.code.toByte())
    val next = byteArrayOf(0x82.toByte(), 0x86.toByte(), 0xBF.toByte(), 0xBE.toByte())
    val ids = IntArray(150) { 2 * it + 1 }
    val batch = ByteArrayOutputStream()
    for (id in ids) batch.write(frameBytes(HEADERS, END_STREAM or END_HEADERS, id, if (id == 1) first else next))
    c.out.write(batch.toByteArray())
    c.out.flush()
    val done = c.responses(*ids)
    val refused = done.count { it.second.reset == 7 } // REFUSED_STREAM
    check(refused > 0) { "all ${ids.size} responses were taken at once" }
    for ((id, r) in done) {
        if (r.reset == 7) continue
        check(r.status == 200 && r.reset == -1 && r.body.toByteArray().contentEquals(BODY)) { "stream $id: ${r.status} ${r.reset} ${r.body.size()}" }
    }
}

// A handler that answers first and reads the body after: the request ends with an empty DATA frame, or with
// trailers, and the handler learns of its end at once (8.1).
private fun bodyAfterResponse(lengths: LinkedBlockingQueue<Long>) = H2().use { c ->
    c.request(1, "/late-body", method = "POST", end = false)
    c.request(3, "/late-body", method = "POST", end = false)
    check(c.responses(1, 3).all { it.second.text == "Hello, World!" })
    c.frame(DATA, 0, 1, "abc".encodeToByteArray())
    c.frame(DATA, 0, 3, "abcd".encodeToByteArray())
    // The ends come once the handlers have read what came before, and wait for more.
    Thread.sleep(200)
    c.frame(DATA, END_STREAM, 1, ByteArray(0))
    c.frame(HEADERS, END_STREAM or END_HEADERS, 3, fieldBlock(listOf("x-sum" to "4")))
    val ended = listOf(lengths.poll(2, TimeUnit.SECONDS), lengths.poll(2, TimeUnit.SECONDS))
    check(ended.sortedBy { it ?: -1 } == listOf(3L, 4L)) { "the handlers read $ended" }
}

// What the client sends on a stream before the server's RST_STREAM reaches it, trailers too, is ignored (5.1): the
// connection goes on.
private fun framesAfterServerReset() = H2().use { c ->
    c.request(1, "/stream-fail", method = "POST", end = false)
    check(c.responses(1).single().second.reset == 2) // INTERNAL_ERROR
    c.frame(DATA, 0, 1, "abc".encodeToByteArray())
    c.frame(HEADERS, END_STREAM or END_HEADERS, 1, fieldBlock(listOf("x-sum" to "3")))
    c.request(3, "/plaintext")
    val r = c.responses(3) { f -> check(f.type != GOAWAY) { "GOAWAY with ${int32(f.payload, 4)}" } }.single().second
    check(r.text == "Hello, World!")
}

// A GOAWAY for an error after the server's graceful one keeps the last stream of the first: the streams above it,
// which the server ignored, can be tried again elsewhere (6.8).
private fun secondGoAwayKeepsLastStream() {
    val server = Server(UringConfig(port = PORT, threads = 1)) {
        it.serveHttp { request, response ->
            if (request.pathEquals(SLOW)) delay(500)
            response.respond(200, null, "ok".encodeToByteArray())
        }
    }.started()
    H2().use { c ->
        c.request(1, "/slow")
        Thread.sleep(100)
        val stopper = thread { runBlocking { server.stop(5.seconds) } }
        val first = c.next()
        check(first.type == GOAWAY && int32(first.payload) == 1)
        c.request(3, "/plaintext")
        c.frame(PING, 0, 0, ByteArray(3)) // FRAME_SIZE_ERROR
        while (true) {
            val f = c.next()
            if (f.type != GOAWAY) continue
            check(int32(f.payload) == 1 && int32(f.payload, 4) == 6) { "GOAWAY ${int32(f.payload)} with ${int32(f.payload, 4)}" }
            break
        }
        stopper.join()
    }
}

// Requests on one connection, each with a field that the server's dynamic table takes (RFC 7541, 6.2.1) and one that
// the request before put there (6.1). About 90 entries fit in its 4096 bytes, so the table turns over again and again.
// Every thousandth block first empties it with two size updates (6.3). Run by LongChecks.
internal fun hpackChurn(requests: Int) {
    val even = "x-even".encodeToByteArray()
    val odd = "x-odd".encodeToByteArray()
    val server = Server(UringConfig(port = PORT, threads = 1)) {
        it.serveHttp { request, response ->
            response.respond(200, null, "${request.header(even)} ${request.header(odd)}".encodeToByteArray())
        }
    }.started()
    H2().use { c ->
        // The connection's window at its largest, 2 GiB, for responses of some 15 bytes each.
        c.windowUpdate(0, Int.MAX_VALUE - 65535)
        val batch = ByteArrayOutputStream()
        val expected = HashMap<Int, String>()
        var n = 0
        while (n < requests) {
            batch.reset()
            expected.clear()
            val ids = IntArray(minOf(100, requests - n)) { 2 * (n + it) + 1 }
            for (id in ids) {
                val block = ByteArrayOutputStream()
                val emptied = n % 1000 == 0
                // Size 0, then 4096 again.
                if (emptied) block.write(byteArrayOf(0x20, 0x3F, 0xE1.toByte(), 0x1F))
                block.write(requestBlock("GET", "/churn", emptyList()))
                val name = if (n % 2 == 0) "x-even" else "x-odd"
                block.write(0x40)
                block.write(name.length)
                block.write(name.toByteArray())
                block.write(n.toString().length)
                block.write(n.toString().toByteArray())
                // The request before's, now behind this one's at 62.
                if (!emptied) block.write(0x80 or 63)
                val before = if (emptied) "null" else "${n - 1}"
                expected[id] = if (n % 2 == 0) "$n $before" else "$before $n"
                batch.write(frameBytes(HEADERS, END_STREAM or END_HEADERS, id, block.toByteArray()))
                n++
            }
            c.out.write(batch.toByteArray())
            c.out.flush()
            for ((id, r) in c.responses(*ids)) {
                check(r.status == 200 && r.text == expected[id]) { "stream $id: ${r.status} ${r.text}, not ${expected[id]}" }
            }
        }
    }
    runBlocking { check(server.stop(5.seconds)) }
}

// --- A client ---------------------------------------------------------------------------------------------------

private val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".encodeToByteArray()

private class Frame(val type: Int, val flags: Int, val stream: Int, val payload: ByteArray)

private class Response {
    var status = 0
    val headers = HashMap<String, String>()
    val trailers = HashMap<String, String>()
    val dataFrames = ArrayList<Int>()
    val body = ByteArrayOutputStream()
    var reset = -1
    var at = 0L
    val text get() = body.toString()
}

private class H2(handshake: Boolean = true, private val ackPings: Boolean = true, receiveBuffer: Int = 0) : AutoCloseable {
    val socket = Socket().apply {
        if (receiveBuffer > 0) receiveBufferSize = receiveBuffer
        connect(InetSocketAddress("127.0.0.1", PORT))
        soTimeout = 5000
        tcpNoDelay = true
    }
    val out = socket.getOutputStream()
    private val input = DataInputStream(socket.getInputStream())
    private val decoder = HpackDecoder()
    private val fields = HeaderList()
    private val scratch = NativeMemory.allocate(65536)

    // What the server lets this client send on the connection, from the WINDOW_UPDATE frames read so far, which are
    // not returned. The server opens it at once to the windows of all its streams.
    var connectionWindow = 65535L
    var maxConnectionWindow = 65535L

    // The largest window the last [upload] had.
    var uploadWindow = 0L

    init {
        if (handshake) {
            out.write(PREFACE)
            frame(SETTINGS, 0, 0, ByteArray(0))
        }
    }

    fun frame(type: Int, flags: Int, stream: Int, payload: ByteArray) {
        out.write(frameBytes(type, flags, stream, payload))
        out.flush()
    }

    fun request(id: Int, path: String, method: String = "GET", end: Boolean = true, extra: List<Pair<String, String>> = emptyList()) =
        frame(HEADERS, END_HEADERS or (if (end) END_STREAM else 0), id, requestBlock(method, path, extra))

    fun windowUpdate(id: Int, increment: Int) = frame(WINDOW_UPDATE, 0, id, int32(increment))

    // The next frame, whatever it is: SETTINGS and PING are acknowledged, and the connection's window kept.
    fun read(): Frame? {
        val header = ByteArray(9)
        try {
            input.readFully(header)
        } catch (_: java.io.EOFException) {
            return null
        }
        val length = ((header[0].toInt() and 0xFF) shl 16) or ((header[1].toInt() and 0xFF) shl 8) or (header[2].toInt() and 0xFF)
        val payload = ByteArray(length).also { input.readFully(it) }
        val f = Frame(header[3].toInt(), header[4].toInt() and 0xFF, int32(header, 5) and 0x7FFFFFFF, payload)
        when {
            f.type == WINDOW_UPDATE && f.stream == 0 -> {
                connectionWindow += int32(payload)
                maxConnectionWindow = maxOf(maxConnectionWindow, connectionWindow)
            }
            f.type == SETTINGS && f.flags == 0 -> frame(SETTINGS, 1, 0, ByteArray(0))
            f.type == PING && f.flags == 0 && ackPings -> frame(PING, 1, 0, f.payload)
        }
        return f
    }

    // The next frame but SETTINGS and the connection's WINDOW_UPDATE.
    fun nextOrNull(): Frame? {
        while (true) {
            val f = read() ?: return null
            if (f.type != SETTINGS && !(f.type == WINDOW_UPDATE && f.stream == 0)) return f
        }
    }

    fun next(): Frame = nextOrNull() ?: error("the connection ended")

    // Sends [size] bytes of body on [id] as the windows let it, with END_STREAM if [end]: the frames of streams that came
    // meanwhile, up to a RST_STREAM on [id], which ends the upload. Windows open by the server's WINDOW_UPDATE frames.
    fun upload(id: Int, size: Int, end: Boolean = true): List<Frame> {
        var stream = 65535L
        uploadWindow = stream
        var sent = 0
        val frames = ArrayList<Frame>()
        while (sent < size) {
            val n = minOf(16384L, connectionWindow, stream, (size - sent).toLong()).toInt()
            if (n <= 0) {
                val f = read() ?: error("the connection ended")
                when {
                    f.type == WINDOW_UPDATE && f.stream == id -> {
                        stream += int32(f.payload)
                        uploadWindow = maxOf(uploadWindow, stream)
                    }
                    f.stream != 0 && f.type != WINDOW_UPDATE -> {
                        frames.add(f)
                        if (f.type == RST_STREAM && f.stream == id) return frames
                    }
                }
                continue
            }
            frame(DATA, if (end && sent + n == size) END_STREAM else 0, id, ByteArray(n) { ((sent + it) % 251).toByte() })
            connectionWindow -= n
            stream -= n
            sent += n
        }
        return frames
    }

    // The status of the response on [id], 0 when none comes, and the code of the RST_STREAM after it: in [seen], or
    // in the frames after them.
    fun statusAndReset(id: Int, seen: List<Frame> = emptyList()): String {
        var status = 0
        val frames = seen.iterator()
        while (true) {
            val f = if (frames.hasNext()) frames.next() else next()
            if (f.stream != id) continue
            if (f.type == HEADERS) status = Response().also { headers(f.payload, it) }.status
            if (f.type == RST_STREAM) return "$status ${int32(f.payload)}"
        }
    }

    // Reads until each of [ids] has ended: the streams in the order they did.
    fun responses(vararg ids: Int, other: (Frame) -> Unit = {}): List<Pair<Int, Response>> {
        val open = ids.associateWith { Response() }
        val done = ArrayList<Pair<Int, Response>>()
        while (done.size < ids.size) {
            val f = next()
            val r = open[f.stream]
            if (r == null) {
                other(f)
                continue
            }
            when (f.type) {
                HEADERS -> headers(f.payload, r)
                DATA -> {
                    r.body.write(f.payload)
                    r.dataFrames.add(f.payload.size)
                }
                RST_STREAM -> r.reset = int32(f.payload)
                else -> other(f)
            }
            if (f.type == RST_STREAM || f.flags and END_STREAM != 0 && (f.type == HEADERS || f.type == DATA)) {
                r.at = System.nanoTime()
                done.add(f.stream to r)
            }
        }
        return done
    }

    private fun headers(block: ByteArray, r: Response) {
        copyToNative(block, 0, scratch, block.size)
        check(decoder.decode(scratch, block.size, fields))
        // A block after the response's head is its trailers.
        val trailers = r.status != 0
        for (i in 0 until fields.count) {
            val name = text(fields.base + fields.nameStart(i), fields.nameLength(i))
            val value = text(fields.base + fields.valueStart(i), fields.valueLength(i))
            when {
                name == ":status" -> r.status = value.toInt()
                trailers -> r.trailers[name] = value
                else -> r.headers[name] = value
            }
        }
    }

    override fun close() {
        socket.close()
        fields.free()
        NativeMemory.free(scratch, 65536)
    }
}

private fun requestBlock(method: String, path: String, extra: List<Pair<String, String>>): ByteArray =
    fieldBlock(listOf(":method" to method, ":scheme" to "http", ":path" to path, ":authority" to "a") + extra)

// Fields as literals without indexing, with new names, and not Huffman-coded (RFC 7541, 6.2.2).
private fun fieldBlock(fields: List<Pair<String, String>>): ByteArray {
    val block = ByteArrayOutputStream()
    for ((name, value) in fields) {
        block.write(0)
        block.write(name.length)
        block.write(name.toByteArray())
        block.write(value.length)
        block.write(value.toByteArray())
    }
    return block.toByteArray()
}

private fun frameBytes(type: Int, flags: Int, stream: Int, payload: ByteArray): ByteArray =
    byteArrayOf((payload.size ushr 16).toByte(), (payload.size ushr 8).toByte(), payload.size.toByte(), type.toByte(), flags.toByte()) +
        int32(stream) + payload

private fun int32(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())

private fun int32(bytes: ByteArray, at: Int = 0) = ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or
    ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)

private fun Server.started(): Server = also { runBlocking { start() } }
