package uring.http.fuzz

import com.code_intelligence.jazzer.api.FuzzedDataProvider
import java.math.BigInteger
import uring.NativeMemory
import uring.copyToNative
import uring.http.BAD_REQUEST
import uring.http.HEADERS_TOO_LARGE
import uring.http.HEAD_INCOMPLETE
import uring.http.HttpRequest
import uring.http.chunkSize
import uring.http.fieldLine
import uring.http.parseHead

// The parsers that take a client's bytes from native memory, called directly, every read checked against the input.

/** Runs [block] with each read of native memory on this thread checked against `[address, address + length)`. */
internal inline fun <T> within(address: Long, length: Int, block: () -> T): T {
    MemoryHooks.enter(address, length)
    try {
        return block()
    } finally {
        MemoryHooks.exit()
    }
}

private const val SIZE = 1 shl 16

/**
 * A request head, whole and in part. What a head parses to, its prefixes must agree with: one that ends before the head
 * is incomplete, not refused, as is any prefix of an incomplete head, since a head comes in pieces. What the request
 * then says of itself lies within its head.
 */
object HeadFuzz {
    private val input = NativeMemory.allocate(SIZE.toLong())
    private val whole = HttpRequest()
    private val part = HttpRequest()

    @JvmStatic
    fun fuzzerTestOneInput(data: FuzzedDataProvider) {
        val split = data.consumeInt(0, SIZE)
        val bytes = data.consumeRemainingAsBytes()
        val n = minOf(bytes.size, SIZE)
        copyToNative(bytes, 0, input, n)
        val length = parse(n, whole)
        val k = split % (n + 1)
        val prefix = parse(k, part)
        when {
            length > 0 -> {
                check(length <= n) { "a head of $length in $n bytes" }
                within(input, length) { inspect(whole, length) }
                if (k >= length) check(prefix == length && same(whole, part)) { "the first $k bytes: $prefix, not $length" }
                else check(prefix == HEAD_INCOMPLETE) { "the first $k bytes of a head of $length: $prefix" }
            }
            length == HEAD_INCOMPLETE -> check(prefix == HEAD_INCOMPLETE) { "the first $k bytes of an incomplete head: $prefix" }
            else -> check(length == BAD_REQUEST || length == HEADERS_TOO_LARGE) { "the result $length" }
        }
    }

    private fun parse(n: Int, request: HttpRequest) = within(input, n) { parseHead(input, n, request) }

    private fun inspect(r: HttpRequest, length: Int) {
        check(r.methodLength > 0 && r.methodStart + r.methodLength <= length) { "the method" }
        check(r.targetLength > 0 && r.targetStart + r.targetLength <= length) { "the target" }
        check(r.pathLength in 0..r.targetLength) { "the path" }
        for (i in 0 until r.headerCount) {
            check(r.headerNameLength(i) > 0 && r.headerNameStart(i) + r.headerNameLength(i) <= length) { "field $i's name" }
            check(r.headerValueLength(i) >= 0 && r.headerValueStart(i) + r.headerValueLength(i) <= length) { "field $i's value" }
        }
        check(r.contentLength >= -1) { "a length of ${r.contentLength}" }
        for (name in NAMES) r.header(name)
        for (i in 0 until r.pathLength) {
            r.pathByte(i)
            r.pathInt(i)
        }
        for (path in PATHS) {
            r.pathEquals(path)
            r.pathStartsWith(path)
        }
        r.methodIs(GET)
    }

    private fun same(a: HttpRequest, b: HttpRequest): Boolean =
        a.methodStart == b.methodStart && a.methodLength == b.methodLength && a.targetStart == b.targetStart &&
            a.targetLength == b.targetLength && a.minorVersion == b.minorVersion && a.headerCount == b.headerCount &&
            a.hasBody == b.hasBody && a.contentLength == b.contentLength && a.keepAlive == b.keepAlive &&
            (0 until a.headerCount).all {
                a.headerNameStart(it) == b.headerNameStart(it) && a.headerNameLength(it) == b.headerNameLength(it) &&
                    a.headerValueStart(it) == b.headerValueStart(it) && a.headerValueLength(it) == b.headerValueLength(it)
            }

    private val NAMES = listOf("host", "content-length", "transfer-encoding", "connection", "expect", "x").map { it.encodeToByteArray() }
    private val PATHS = listOf("/", "/a", "/plaintext").map { it.encodeToByteArray() }
    private val GET = "GET".encodeToByteArray()
}

/**
 * A chunk's line and a trailer's field line, against the grammar of RFC 9112, 7.1 and 5, written as regular expressions:
 * a chunk's size, or -1 for a line that does not match or a size above 2^60, and whether a field line matches.
 */
object LineFuzz {
    private val input = NativeMemory.allocate(SIZE.toLong())

    @JvmStatic
    fun fuzzerTestOneInput(bytes: ByteArray) {
        val n = minOf(bytes.size, SIZE)
        copyToNative(bytes, 0, input, n)
        val line = String(bytes, 0, n, Charsets.ISO_8859_1)
        val size = within(input, n) { chunkSize(input, n) }
        val expected = deep(line) { CHUNK_LINE.matchEntire(line)?.let { BigInteger(it.groupValues[1], 16) } }
            ?.let { if (it > BigInteger.ONE.shiftLeft(60)) -1L else it.toLong() } ?: -1L
        check(size == expected) { "the chunk line ${quote(line)}: $size, not $expected" }
        val field = within(input, n) { fieldLine(input, n) }
        check(field == FIELD_LINE.matches(line)) { "the field line ${quote(line)}: $field" }
    }

    /**
     * Runs [block] on a thread with a stack of 1 GiB for a [line] of more than 256 characters: java.util.regex recurses
     * for each repeat of a group, as for each character of a quoted string, and a line of 64 KiB would overflow the
     * stack of the fuzzer's thread.
     */
    private fun <T> deep(line: String, block: () -> T): T {
        if (line.length <= 256) return block()
        var result: Result<T>? = null
        val thread = Thread(null, { result = runCatching(block) }, "regex", 1L shl 30)
        thread.start()
        thread.join()
        return result!!.getOrThrow()
    }

    private const val TOKEN = "[!#\$%&'*+\\-.^_`|~0-9A-Za-z]+"
    private const val QUOTED = "\"(?:[\\t \\x21\\x23-\\x5B\\x5D-\\x7E\\x80-\\xFF]|\\\\[\\t \\x21-\\x7E\\x80-\\xFF])*\""
    private val CHUNK_LINE = Regex("([0-9A-Fa-f]+)(?:[ \\t]*;[ \\t]*$TOKEN(?:[ \\t]*=[ \\t]*(?:$TOKEN|$QUOTED))?)*")
    private val FIELD_LINE = Regex("$TOKEN:[\\t \\x21-\\x7E\\x80-\\xFF]*")
}

internal fun quote(s: String) = s.map { if (it in ' '..'~') "$it" else "\\x%02x".format(it.code) }.joinToString("", "\"", "\"")
