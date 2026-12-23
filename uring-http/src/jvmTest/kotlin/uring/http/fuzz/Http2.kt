package uring.http.fuzz

import com.code_intelligence.jazzer.api.FuzzedDataProvider
import java.io.ByteArrayOutputStream

private const val DATA = 0
private const val HEADERS = 1
private const val PRIORITY = 2
private const val RST_STREAM = 3
private const val SETTINGS = 4
private const val PING = 6
private const val GOAWAY = 7
private const val WINDOW_UPDATE = 8
private const val CONTINUATION = 9

private const val END_STREAM = 0x1
private const val ACK = 0x1
private const val END_HEADERS = 0x4
private const val PADDED = 0x8
private const val PRIORITY_FLAG = 0x20

private val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".encodeToByteArray()

/**
 * An HTTP/2 connection with prior knowledge: frames of every type, most of them as a client would send them and some
 * not, cut anywhere. Requests take the paths of [LoopbackServer], their header blocks valid or not. The server must not
 * fail or hang, and what it sends must be frames that respect the client's settings and flow-control windows, on the
 * streams the client opened, with header blocks that the JDK's HPACK decoder takes.
 */
object Http2Fuzz {
    @JvmStatic
    fun fuzzerInitialize() = LoopbackServer.start()

    @JvmStatic
    fun fuzzerTestOneInput(data: FuzzedDataProvider) {
        val cuts = LoopbackServer.cuts(data)
        val client = Http2Client(data)
        val output = LoopbackServer.exchange(client.frames(), cuts)
        client.verify(output.toByteArray(), output.reset)
        LoopbackServer.settle()
    }
}

private class Http2Client(private val data: FuzzedDataProvider) {
    private val out = ByteArrayOutputStream()
    private var nextId = 1
    private val opened = LinkedHashSet<Int>()
    private val log = StringBuilder()

    // The most the client let the server send: on a stream, the largest initial window it set and what it added to the
    // stream's window; on the connection, its first window and what it added. And the largest frame it allowed.
    private var maxInitial = 65535L
    private val streamCredit = HashMap<Int, Long>()
    private var connectionCredit = 65535L
    private var maxFrame = 16384

    fun frames(): ByteArray {
        out.write(PREFACE)
        if (data.consumeInt(0, 15) == 0) raw() else settings(ack = false)
        repeat(data.consumeInt(0, 24)) {
            when (data.consumeInt(0, 11)) {
                0, 1, 2 -> request()
                3, 4 -> data()
                5 -> windowUpdate()
                6 -> settings(ack = data.consumeInt(0, 3) == 0)
                7 -> frame(RST_STREAM, 0, stream(), bytes(if (data.consumeInt(0, 15) == 0) data.consumeInt(0, 8) else 4))
                8 -> frame(PING, if (data.consumeInt(0, 7) == 0) ACK else 0, if (data.consumeInt(0, 15) == 0) stream() else 0, bytes(if (data.consumeInt(0, 15) == 0) data.consumeInt(0, 16) else 8))
                9 -> frame(PRIORITY, 0, stream(), bytes(if (data.consumeInt(0, 15) == 0) data.consumeInt(0, 8) else 5))
                10 -> if (data.consumeBoolean()) trailers() else frame(GOAWAY, 0, 0, bytes(8 + data.consumeInt(0, 8)))
                else -> if (data.consumeBoolean()) raw() else frame(CONTINUATION, data.consumeInt(0, 255), stream(), bytes(data.consumeInt(0, 32)))
            }
        }
        return out.toByteArray()
    }

    private fun stream(): Int = when (data.consumeInt(0, 7)) {
        0 -> 0
        1 -> data.consumeInt(0, Int.MAX_VALUE)
        2 -> nextId
        else -> if (opened.isEmpty()) 1 else opened.elementAt(data.consumeInt(0, opened.size - 1))
    }

    private fun bytes(n: Int) = data.consumeBytes(n).copyOf(n)

    private fun frame(type: Int, flags: Int, id: Int, payload: ByteArray) {
        track(type, flags, id, payload)
        if (log.length < 2000) log.append("${frameName(type)}($flags) $id [${payload.size}], ")
        out.write(payload.size ushr 16)
        out.write(payload.size ushr 8)
        out.write(payload.size)
        out.write(type)
        out.write(flags)
        out.write(int32(id))
        out.write(payload)
    }

    // What a frame lets the server do, at the most: open the stream to a response, and send more in a window or a
    // frame. Taken from every frame the client sends, whether the server accepts the frame or not.
    private fun track(type: Int, flags: Int, id: Int, payload: ByteArray) {
        when (type) {
            HEADERS -> opened += id
            SETTINGS -> if (flags and ACK == 0) for (i in 0 until payload.size / 6) {
                val setting = u8(payload, 6 * i) shl 8 or u8(payload, 6 * i + 1)
                val value = int31(payload, 6 * i + 2).toLong() + if (u8(payload, 6 * i + 2) >= 0x80) 1L shl 31 else 0
                if (setting == 4 && value <= Int.MAX_VALUE) maxInitial = maxOf(maxInitial, value)
                if (setting == 5 && value in 16384..(1L shl 24) - 1) maxFrame = maxOf(maxFrame, value.toInt())
            }
            WINDOW_UPDATE -> if (payload.size >= 4) {
                val increment = int31(payload, 0).toLong()
                if (id == 0) connectionCredit += increment else streamCredit.merge(id, increment, Long::plus)
            }
        }
    }

    private fun raw() = frame(data.consumeInt(0, 255), data.consumeInt(0, 255), stream(), bytes(data.consumeInt(0, 64)))

    private fun request() {
        val id = if (data.consumeInt(0, 3) == 0) stream() else nextId.also { nextId += 2 }
        val block = if (data.consumeInt(0, 7) == 0) bytes(data.consumeInt(0, 64)) else block(request = true)
        headers(id, block, endStream = data.consumeBoolean())
    }

    private fun trailers() {
        val id = if (opened.isEmpty()) 1 else opened.elementAt(data.consumeInt(0, opened.size - 1))
        headers(id, block(request = false), endStream = data.consumeInt(0, 7) != 0)
    }

    // A HEADERS frame and the CONTINUATION frames that the block is split into, padded and with priority or not.
    private fun headers(id: Int, block: ByteArray, endStream: Boolean) {
        val pieces = data.consumeInt(1, 3)
        val first = if (pieces == 1) block.size else data.consumeInt(0, block.size)
        val padding = if (data.consumeInt(0, 7) == 0) data.consumeInt(0, 20) else -1
        val priority = data.consumeInt(0, 7) == 0
        val payload = ByteArrayOutputStream()
        if (padding >= 0) payload.write(padding)
        if (priority) payload.write(int32(if (data.consumeBoolean()) id else data.consumeInt(0, Int.MAX_VALUE)) + byteArrayOf(16))
        payload.write(block, 0, first)
        if (padding > 0) payload.write(ByteArray(padding))
        var flags = (if (endStream) END_STREAM else 0) or (if (padding >= 0) PADDED else 0) or (if (priority) PRIORITY_FLAG else 0)
        if (pieces == 1) flags = flags or END_HEADERS
        frame(HEADERS, flags, id, payload.toByteArray())
        var at = first
        for (piece in 2..pieces) {
            val end = if (piece == pieces) block.size else data.consumeInt(at, block.size)
            val last = piece == pieces && data.consumeInt(0, 15) != 0
            frame(CONTINUATION, if (last) END_HEADERS else 0, id, block.copyOfRange(at, end))
            at = end
        }
    }

    private fun data() {
        val id = stream()
        val length = when (data.consumeInt(0, 4)) {
            0 -> 0
            1 -> data.consumeInt(0, 100)
            2 -> 16384
            else -> data.consumeInt(0, 20000)
        }
        val padding = if (data.consumeInt(0, 7) == 0) data.consumeInt(0, 255) else -1
        val payload = ByteArray(length + (if (padding >= 0) 1 + padding else 0)) { (it % 251).toByte() }
        if (padding >= 0) payload[0] = padding.toByte()
        frame(DATA, (if (data.consumeBoolean()) END_STREAM else 0) or (if (padding >= 0) PADDED else 0), id, payload)
    }

    private fun windowUpdate() {
        val id = if (data.consumeBoolean()) 0 else stream()
        val increment = when (data.consumeInt(0, 6)) {
            0 -> 0
            1 -> 1
            2 -> 65535
            3 -> 1 shl 20
            4 -> Int.MAX_VALUE
            else -> data.consumeInt(0, Int.MAX_VALUE)
        }
        frame(WINDOW_UPDATE, 0, id, if (data.consumeInt(0, 15) == 0) bytes(data.consumeInt(0, 8)) else int32(increment))
    }

    private fun settings(ack: Boolean) {
        val id = if (data.consumeInt(0, 15) == 0) stream() else 0
        if (ack) return frame(SETTINGS, ACK, id, bytes(if (data.consumeInt(0, 15) == 0) data.consumeInt(0, 12) else 0))
        val payload = ByteArrayOutputStream()
        repeat(data.consumeInt(0, 3)) {
            val choice = data.consumeInt(0, 8)
            val setting = when (choice) {
                in 0..5 -> choice + 1
                6 -> 8
                7 -> data.consumeInt(0, 0xFFFF)
                else -> data.consumeInt(1, 6)
            }
            val value = when (data.consumeInt(0, 9)) {
                0 -> 0L
                1 -> 1L
                2 -> 16384L
                3 -> 65535L
                4 -> (1L shl 24) - 1
                5 -> 1L shl 24
                6 -> Int.MAX_VALUE.toLong()
                7 -> 1L shl 31
                else -> data.consumeLong(0, 0xFFFFFFFFL)
            }
            payload.write(byteArrayOf((setting ushr 8).toByte(), setting.toByte()) + int32(value.toInt()))
        }
        if (data.consumeInt(0, 15) == 0) payload.write(bytes(data.consumeInt(1, 5)))
        frame(SETTINGS, 0, id, payload.toByteArray())
    }

    // A header block from a few representations (RFC 7541, 6), its strings without Huffman coding.
    private fun block(request: Boolean): ByteArray {
        val b = ByteArrayOutputStream()
        if (data.consumeInt(0, 15) == 0) integer(b, 5, 0x20, if (data.consumeBoolean()) 4096 else data.consumeInt(0, 8192))
        val fields = ArrayList<Pair<String, String>>()
        if (request && data.consumeInt(0, 7) != 0) {
            fields += ":method" to pick(METHODS)
            fields += ":scheme" to "http"
            fields += ":path" to pick(LoopbackServer.PATHS)
            fields += ":authority" to "a"
            if (data.consumeInt(0, 7) == 0) fields.removeAt(data.consumeInt(0, 3))
        }
        repeat(data.consumeInt(0, 4)) {
            val field = pick(NAMES) to (if (data.consumeBoolean()) pick(VALUES) else data.consumeAsciiString(data.consumeInt(0, 20)))
            fields.add(data.consumeInt(0, fields.size), field)
        }
        for ((name, value) in fields) {
            val index = STATIC_NAMES[name]
            when (data.consumeInt(0, 4)) {
                0 -> literal(b, 0x40, 6, name, value)
                1 -> literal(b, 0x10, 4, name, value)
                2 -> if (index != null) {
                    integer(b, 4, 0x00, index)
                    string(b, value)
                } else literal(b, 0x00, 4, name, value)
                3 -> integer(b, 7, 0x80, 62 + data.consumeInt(0, 4))
                else -> literal(b, 0x00, 4, name, value)
            }
        }
        return b.toByteArray()
    }

    private fun literal(b: ByteArrayOutputStream, flags: Int, prefix: Int, name: String, value: String) {
        integer(b, prefix, flags, 0)
        string(b, name)
        string(b, value)
    }

    private fun integer(b: ByteArrayOutputStream, prefix: Int, flags: Int, value: Int) {
        val max = (1 shl prefix) - 1
        if (value < max) return b.write(flags or value)
        b.write(flags or max)
        var rest = value - max
        while (rest >= 128) {
            b.write(rest and 0x7F or 0x80)
            rest = rest ushr 7
        }
        b.write(rest)
    }

    private fun string(b: ByteArrayOutputStream, s: String) {
        val bytes = s.toByteArray(Charsets.ISO_8859_1)
        integer(b, 7, 0, bytes.size)
        b.write(bytes)
    }

    private fun <T> pick(list: List<T>): T = list[data.consumeInt(0, list.size - 1)]

    fun verify(output: ByteArray, reset: Boolean) {
        try {
            checkFrames(output, reset)
        } catch (failure: IllegalStateException) {
            throw IllegalStateException("${failure.message}; the client sent $log", failure)
        }
    }

    private fun checkFrames(output: ByteArray, reset: Boolean) {
        val decoder = JdkDecoder()
        // The streams with a final head, then those ended.
        val answered = HashSet<Int>()
        val ended = HashSet<Int>()
        val sent = HashMap<Int, Long>()
        var total = 0L
        var at = 0
        while (output.size - at >= 9) {
            val length = u8(output, at) shl 16 or (u8(output, at + 1) shl 8) or u8(output, at + 2)
            val type = u8(output, at + 3)
            val flags = u8(output, at + 4)
            val id = int31(output, at + 5)
            if (output.size - at - 9 < length) break
            val what = "frame ${frameName(type)} on stream $id at $at"
            check(length <= maxFrame) { "$what: $length bytes, the client allowed $maxFrame" }
            if (at == 0) check(type == SETTINGS && flags and ACK == 0) { "$what: the first is not SETTINGS" }
            when (type) {
                DATA -> {
                    check(id in opened) { "$what: DATA on a stream the client did not open" }
                    check(id in answered && id !in ended) { "$what: DATA ${if (id in ended) "after the stream ended" else "before the head"}" }
                    if (flags and END_STREAM != 0) ended += id
                    val onStream = sent.merge(id, length.toLong(), Long::plus)!!
                    total += length
                    check(onStream <= maxInitial + (streamCredit[id] ?: 0)) { "$what: $onStream bytes on the stream, past its window" }
                    check(total <= connectionCredit) { "$what: $total bytes on the connection, past its window" }
                }
                HEADERS -> {
                    check(id in opened) { "$what: HEADERS on a stream the client did not open" }
                    check(flags and (END_HEADERS or PADDED or PRIORITY_FLAG) == END_HEADERS) { "$what: flags $flags" }
                    val fields = decoder.decode(output.copyOfRange(at + 9, at + 9 + length), length)
                    check(fields != null) { "$what: a block the JDK refuses: ${decoder.refusal}" }
                    check(id !in ended) { "$what: HEADERS after the stream ended" }
                    if (id in answered) {
                        // Trailers (RFC 9113, 8.1): they end the stream, and have no pseudo-header fields.
                        check(flags and END_STREAM != 0 && fields.none { it.first.startsWith(":") }) { "$what: trailers $fields" }
                    } else {
                        val status = fields.firstOrNull()?.takeIf { it.first == ":status" }?.second
                        check(status != null && Regex("[1-5]\\d\\d").matches(status)) { "$what: $fields" }
                        if (!status.startsWith("1")) answered += id
                    }
                    if (flags and END_STREAM != 0) ended += id
                }
                RST_STREAM -> check(id != 0 && length == 4) { what }
                SETTINGS -> check(id == 0 && length % 6 == 0 && (flags and ACK == 0 || length == 0)) { what }
                PING -> check(id == 0 && length == 8) { what }
                GOAWAY -> check(id == 0 && length >= 8) { what }
                WINDOW_UPDATE -> check(length == 4 && int31(output, at + 9) > 0) { what }
                else -> throw AssertionError("$what: a frame the server does not send")
            }
            at += 9 + length
        }
        check(at == output.size || reset) { "the output ends ${output.size - at} bytes into a frame" }
    }

    private companion object {
        val METHODS = listOf("GET", "POST", "HEAD", "PUT", "CONNECT", "OPTIONS")
        val NAMES = listOf(
            ":method", ":scheme", ":path", ":authority", ":status", ":protocol", "content-length", "te", "connection",
            "host", "cookie", "x", "X-Upper", "", "transfer-encoding", "keep-alive", "upgrade", "expect",
        )
        val VALUES = listOf("GET", "POST", "http", "/", "/e", "*", "trailers", "0", "1", "5", "70000", "-1", "chunked", "a", "a b", "a\u0000b", "100-continue", "")
        val STATIC_NAMES = mapOf(
            ":authority" to 1, ":method" to 2, ":path" to 4, ":scheme" to 6, ":status" to 8, "content-length" to 28,
            "cookie" to 32, "expect" to 35, "host" to 38, "transfer-encoding" to 57,
        )
    }
}

private fun int32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
private fun u8(b: ByteArray, at: Int) = b[at].toInt() and 0xFF
private fun int31(b: ByteArray, at: Int) = (u8(b, at) shl 24 or (u8(b, at + 1) shl 16) or (u8(b, at + 2) shl 8) or u8(b, at + 3)) and 0x7FFFFFFF
private fun frameName(type: Int) = listOf("DATA", "HEADERS", "PRIORITY", "RST_STREAM", "SETTINGS", "PUSH_PROMISE", "PING", "GOAWAY", "WINDOW_UPDATE", "CONTINUATION").getOrElse(type) { "type $type" }
