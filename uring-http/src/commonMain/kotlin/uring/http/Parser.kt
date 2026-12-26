package uring.http

import uring.copyFromNative
import uring.getByte
import uring.getInt
import uring.getLong
import uring.getShort

// An HTTP/1.1 request head (RFC 9112, 2-5), parsed in native memory where it lies. The request keeps offsets from
// the head's address, so a head in a provided buffer is never copied.

internal const val HEAD_INCOMPLETE = 0
internal const val BAD_REQUEST = -400
internal const val HEADERS_TOO_LARGE = -431
internal const val NOT_IMPLEMENTED = -501

private const val CR: Byte = 13
private const val LF: Byte = 10
private const val SP: Byte = 32
private const val HTAB: Byte = 9
private const val COLON: Byte = 58

// The classes of bytes the parser checks, as bit masks of ASCII: bit c of LOW for c < 64, bit c - 64 of HIGH for the
// rest. A shift takes its count modulo 64, so one shift serves both halves. HttpChecks holds them to their definitions.
// Each test stays within 35 bytes of bytecode, which HotSpot inlines wherever it is called.

// tchar (RFC 9110, 5.6.2): digits, letters and !#$%&'*+-.^_`|~.
private const val TCHAR_LOW = 0x03FF_6CFA_0000_0000L
private const val TCHAR_HIGH = 0x57FF_FFFF_C7FF_FFFEL

internal fun isTchar(b: Byte): Boolean = b >= 0 && ((if (b < 64) TCHAR_LOW else TCHAR_HIGH) ushr b.toInt()) and 1L != 0L

// field-vchar, SP and HTAB (RFC 9110, 5.5): what a field value may hold, obs-text (0x80 to 0xFF) included.
private const val FIELD_LOW = -0x0000_0000_FFFF_FE00L // 0xFFFF_FFFF_0000_0200: HTAB and 0x20 to 0x3F
private const val FIELD_HIGH = 0x7FFF_FFFF_FFFF_FFFFL

internal fun isFieldByte(b: Byte): Boolean = b < 0 || ((if (b < 64) FIELD_LOW else FIELD_HIGH) ushr b.toInt()) and 1L != 0L

// What Host may hold (RFC 9110, 7.2): the characters of uri-host and port (RFC 3986, 3.2.2), as Go checks them:
// digits, letters and -._~%!$&'()*+,;=:[].
private const val HOST_LOW = 0x2FFF_7FF2_0000_0000L
private const val HOST_HIGH = 0x47FF_FFFE_AFFF_FFFEL

internal fun isHostByte(b: Byte): Boolean = b >= 0 && ((if (b < 64) HOST_LOW else HOST_HIGH) ushr b.toInt()) and 1L != 0L

// Eight bytes at a time (SWAR), which on the JVM is one read of memory where a byte at a time is eight. A word is read
// little-endian, as both architectures read one: the byte at the lowest address is its lowest. Each test sets the high
// bit of the bytes of its class, exactly up to the first of them: a borrow can set one falsely only above a true one,
// so the lowest bit set is the first byte of the class, and no bit is set when no byte is in it.
private const val ONES = 0x0101_0101_0101_0101L
private const val HIGHS = -0x7F7F_7F7F_7F7F_7F80L // 0x8080_8080_8080_8080
private const val DELS = 0x7F7F_7F7F_7F7F_7F7FL

/** The bytes of [w] below 0x20 and DEL: the bytes no field value holds, and HTAB, which one does. */
internal fun controls(w: Long): Long = ((w - 0x2020_2020_2020_2020L) or ((w xor DELS) - ONES)) and w.inv() and HIGHS

/** The bytes of [w] up to SP and DEL: where a request target stops. */
internal fun targetStops(w: Long): Long = ((w - 0x2121_2121_2121_2121L) or ((w xor DELS) - ONES)) and w.inv() and HIGHS

private val CONTENT_LENGTH = "content-length".encodeToByteArray()
private val TRANSFER_ENCODING = "transfer-encoding".encodeToByteArray()
private val CONNECTION = "connection".encodeToByteArray()
private val CLOSE = "close".encodeToByteArray()
private val KEEP_ALIVE = "keep-alive".encodeToByteArray()
private val CHUNKED = "chunked".encodeToByteArray()
private val EXPECT = "expect".encodeToByteArray()
private val CONTINUE = "100-continue".encodeToByteArray()

const val MAX_HEADERS = 64

/** What [HttpRequest.readBody] takes at most when not told: about the largest array. */
const val MAX_BODY_ARRAY = Int.MAX_VALUE - 8

/**
 * Ends a request with [status]. [HttpRequest.receiveBody] throws it when the body cannot be read: 413 when it is
 * larger than the server takes, 400 when it is malformed or ends early, 408 when the client stops sending it. A
 * handler can throw it too. Either way the request is answered with [status], unless a response was written.
 */
class HttpException(val status: Int, message: String) : RuntimeException(message)

/** Where a request's body comes from: the connection on HTTP/1.1, the stream on HTTP/2. */
@PublishedApi
internal abstract class BodySource {
    /** The next part of [request]'s body, as [HttpRequest.receiveBody] gives it. */
    abstract suspend fun next(request: HttpRequest): Boolean
}

class HttpRequest internal constructor() {
    /** Where the head lies; every offset below is from here. */
    var base: Long = 0
        internal set

    /** Where the method starts: after the empty lines that came before the request line, in HTTP/1.1. */
    var methodStart = 0
        internal set
    var methodLength = 0
        internal set
    var targetStart = 0
        internal set
    var targetLength = 0
        internal set

    /** 0 for HTTP/1.0, 1 for HTTP/1.1 and the later HTTP/1.x, which are served as HTTP/1.1 (RFC 9110, 2.5). */
    var minorVersion = 1
        internal set
    var headerCount = 0
        internal set
    internal val headers = IntArray(4 * MAX_HEADERS)
    /** A body follows the head: Content-Length is not 0, the body is chunked, or an HTTP/2 stream goes on. */
    var hasBody = false
        internal set

    /** The length of the body: 0 without one, -1 when it is not known ahead, as a chunked one is. */
    var contentLength = 0L
        internal set
    var keepAlive = true
        internal set

    internal var chunked = false

    /** The client waits for 100 (Continue) before it sends the body (RFC 9110, 10.1.1). */
    internal var expectContinue = false

    internal var body: BodySource? = null

    /** Where the part of the body that [receiveBody] gave lies. It can be read until the next call or the response. */
    var bodyAddress = 0L
        internal set
    var bodyLength = 0
        internal set

    /**
     * Waits for the next part of the body: true with it at [bodyAddress] and [bodyLength], false once all of it is read.
     * The parts lie where the input does, so a body larger than memory can be read. Throws [HttpException] when the body
     * cannot be read: the handler can let it go, and the request is answered with its status.
     *
     * Read the body before responding. What is left of it once the handler returns is read and dropped while it is small,
     * up to 64 KiB. A larger rest closes the connection over HTTP/1.1, and over HTTP/2 ends the stream with RST_STREAM
     * NO_ERROR (RFC 9113, 8.1).
     */
    suspend fun receiveBody(): Boolean = body?.next(this) ?: false

    /** Reads the whole body into an array, or throws [HttpException] with 413 when it is longer than [limit]. */
    suspend fun readBody(limit: Int = MAX_BODY_ARRAY): ByteArray {
        require(limit in 0..MAX_BODY_ARRAY) { "No array holds $limit bytes" }
        val declared = contentLength
        if (declared > limit) throw HttpException(413, "A body of $declared bytes, larger than $limit")
        var bytes = ByteArray(if (declared >= 0) declared.toInt() else minOf(limit, 8192))
        var size = 0
        while (receiveBody()) {
            val n = bodyLength
            if (n > limit - size) throw HttpException(413, "A body larger than $limit bytes")
            if (n > bytes.size - size) bytes = bytes.copyOf(maxOf(size + n, minOf(limit.toLong(), 2L * bytes.size).toInt()))
            copyFromNative(bodyAddress, bytes, size, n)
            size += n
        }
        return if (size == bytes.size) bytes else bytes.copyOf(size)
    }

    /** The length of the path: the target up to its `?`. */
    val pathLength: Int
        get() {
            for (i in 0 until targetLength) if (getByte(base + targetStart + i) == '?'.code.toByte()) return i
            return targetLength
        }

    fun pathByte(i: Int): Byte = getByte(base + targetStart + i)

    fun methodIs(method: ByteArray): Boolean = equalsAt(methodStart, methodLength, method)

    fun pathEquals(path: ByteArray): Boolean = targetLength >= path.size && equalsAt(targetStart, path.size, path) &&
        (targetLength == path.size || pathByte(path.size) == '?'.code.toByte())

    fun pathStartsWith(prefix: ByteArray): Boolean = targetLength >= prefix.size && equalsAt(targetStart, prefix.size, prefix)

    /** The path from [from] to its end as a signed 32-bit decimal, or null. */
    fun pathInt(from: Int): Int? {
        val end = pathLength
        if (from >= end || end - from > 11) return null
        var i = from
        val negative = pathByte(i) == '-'.code.toByte()
        if (negative) i++
        if (i == end) return null
        var value = 0L
        while (i < end) {
            val d = pathByte(i++) - '0'.code.toByte()
            if (d !in 0..9) return null
            value = value * 10 + d
        }
        if (negative) value = -value
        return if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else null
    }

    fun headerNameStart(i: Int) = headers[4 * i]
    fun headerNameLength(i: Int) = headers[4 * i + 1]
    fun headerValueStart(i: Int) = headers[4 * i + 2]
    fun headerValueLength(i: Int) = headers[4 * i + 3]

    /** The first value of the header named [lowercaseName], as a String, or null. */
    fun header(lowercaseName: ByteArray): String? {
        for (i in 0 until headerCount) {
            if (equalsIgnoreCaseAt(headerNameStart(i), headerNameLength(i), lowercaseName)) {
                val bytes = ByteArray(headerValueLength(i))
                uring.copyFromNative(base + headerValueStart(i), bytes, 0, bytes.size)
                return bytes.decodeToString()
            }
        }
        return null
    }

    internal fun addHeader(nameStart: Int, nameLength: Int, valueStart: Int, valueLength: Int) {
        val i = 4 * headerCount++
        headers[i] = nameStart
        headers[i + 1] = nameLength
        headers[i + 2] = valueStart
        headers[i + 3] = valueLength
    }

    // Counted loops, not over indices: Kotlin/Native would make the range an object, and then the call a GC frame.
    internal fun equalsAt(start: Int, length: Int, expected: ByteArray): Boolean {
        if (length != expected.size) return false
        val at = base + start
        var i = 0
        while (i < length) {
            if (getByte(at + i) != expected[i]) return false
            i++
        }
        return true
    }

    internal fun equalsIgnoreCaseAt(start: Int, length: Int, lowercase: ByteArray): Boolean {
        if (length != lowercase.size) return false
        val at = base + start
        var i = 0
        while (i < length) {
            val b = getByte(at + i).toInt()
            if ((if (b >= 'A'.code && b <= 'Z'.code) b + 32 else b) != lowercase[i].toInt()) return false
            i++
        }
        return true
    }

    /** Whether the comma-separated value at [start] lists [lowercaseToken] (RFC 9110, 5.6.1). */
    internal fun listsToken(start: Int, length: Int, lowercaseToken: ByteArray): Boolean {
        var i = start
        val end = start + length
        while (i < end) {
            while (i < end && (getByte(base + i) == SP || getByte(base + i) == HTAB || getByte(base + i) == ','.code.toByte())) i++
            var j = i
            while (j < end && getByte(base + j) != ','.code.toByte()) j++
            var k = j
            while (k > i && (getByte(base + k - 1) == SP || getByte(base + k - 1) == HTAB)) k--
            if (equalsIgnoreCaseAt(i, k - i, lowercaseToken)) return true
            i = j
        }
        return false
    }
}

/**
 * Parses the head at `[address, address + length)` into [request]: its length with the final CRLF, [HEAD_INCOMPLETE]
 * when it has not all arrived, or [BAD_REQUEST] / [HEADERS_TOO_LARGE]. The empty lines before it are part of it.
 */
internal fun parseHead(address: Long, length: Int, request: HttpRequest): Int {
    request.base = address
    val end = address + length
    var p = address

    // A server SHOULD ignore at least one empty line before the request line (RFC 9112, 2.2), so it ignores them all:
    // with the head, they count toward its limit.
    while (p < end && getByte(p) == CR) {
        if (p + 1 == end) return HEAD_INCOMPLETE
        if (getByte(p + 1) != LF) return BAD_REQUEST
        p += 2
    }
    val method = p

    // request-line = method SP request-target SP HTTP-version CRLF (RFC 9112, 3)
    p = tcharsEnd(p, end)
    if (p == end) return HEAD_INCOMPLETE
    if (p == method || getByte(p) != SP) return BAD_REQUEST
    request.methodStart = (method - address).toInt()
    request.methodLength = (p - method).toInt()
    p++
    val target = p
    p = targetEnd(p, end)
    if (p == end) return HEAD_INCOMPLETE
    if (p == target || getByte(p) != SP) return BAD_REQUEST
    if (!hasTargetForm(target, p, request)) return BAD_REQUEST
    request.targetStart = (target - address).toInt()
    request.targetLength = (p - target).toInt()
    p++
    if (end - p < 10) return if (prefixOfVersion(p, end)) HEAD_INCOMPLETE else BAD_REQUEST
    val version = getLong(p)
    if (version and 0x00FF_FFFF_FFFF_FFFFL != HTTP_1_) return BAD_REQUEST
    val minor = (version ushr 56).toInt()
    request.minorVersion = when {
        minor == '0'.code -> 0
        minor >= '1'.code && minor <= '9'.code -> 1
        else -> return BAD_REQUEST
    }
    if (getShort(p + 8) != CRLF) return BAD_REQUEST
    p += 10

    // *( field-line CRLF ) CRLF (RFC 9112, 5); obs-fold and bare LF are refused.
    var count = 0
    var contentLength = -1L
    var codings = 0
    var expect = false
    var keepAlive = request.minorVersion == 1
    var close = false
    var hosts = 0
    while (true) {
        if (p == end) return HEAD_INCOMPLETE
        if (getByte(p) == CR) {
            if (p + 1 == end) return HEAD_INCOMPLETE
            if (getByte(p + 1) != LF) return BAD_REQUEST
            p += 2
            break
        }
        val name = p
        p = tcharsEnd(p, end)
        if (p == end) return HEAD_INCOMPLETE
        if (p == name || getByte(p) != COLON) return BAD_REQUEST
        val nameLength = (p - name).toInt()
        p++
        while (p < end && (getByte(p) == SP || getByte(p) == HTAB)) p++
        val value = p
        p = fieldBytesEnd(p, end)
        if (p == end) return HEAD_INCOMPLETE
        if (getByte(p) != CR) return BAD_REQUEST
        if (p + 1 == end) return HEAD_INCOMPLETE
        if (getByte(p + 1) != LF) return BAD_REQUEST
        var valueEnd = p
        while (valueEnd > value && (getByte(valueEnd - 1) == SP || getByte(valueEnd - 1) == HTAB)) valueEnd--
        p += 2
        if (count == MAX_HEADERS) return HEADERS_TOO_LARGE
        val h = 4 * count++
        request.headers[h] = (name - address).toInt()
        request.headers[h + 1] = nameLength
        request.headers[h + 2] = (value - address).toInt()
        request.headers[h + 3] = (valueEnd - value).toInt()
        request.headerCount = count
        val nameStart = (name - address).toInt()
        val valueStart = (value - address).toInt()
        val valueLength = (valueEnd - value).toInt()
        when (nameLength) {
            // The name's bytes are tchars: OR 0x20 makes one a lowercase letter only when it is that letter.
            4 -> if (getInt(name) or 0x2020_2020 == HOST) {
                // One Host, whose value is a host and port or empty (RFC 9112, 3.2).
                if (++hosts > 1) return BAD_REQUEST
                if (!hostBytes(value, valueEnd)) return BAD_REQUEST
            }
            // One Content-Length, of digits (RFC 9110, 8.6): a list of them, even of one value, is refused.
            14 -> if (request.equalsIgnoreCaseAt(nameStart, nameLength, CONTENT_LENGTH)) {
                if (contentLength >= 0) return BAD_REQUEST
                contentLength = decimal(value, valueLength)
                if (contentLength < 0) return BAD_REQUEST
            }
            17 -> if (request.equalsIgnoreCaseAt(nameStart, nameLength, TRANSFER_ENCODING)) {
                codings = transferCodings(request, valueStart, valueLength, codings or TRANSFER)
            }
            6 -> if (request.equalsIgnoreCaseAt(nameStart, nameLength, EXPECT)) {
                if (request.listsToken(valueStart, valueLength, CONTINUE)) expect = true
            }
            10 -> if (request.equalsIgnoreCaseAt(nameStart, nameLength, CONNECTION)) {
                // Several lines are one list (RFC 9110, 5.3), and `close` in it wins (RFC 9112, 9.3).
                if (request.listsToken(valueStart, valueLength, CLOSE)) close = true
                else if (request.listsToken(valueStart, valueLength, KEEP_ALIVE)) keepAlive = true
            }
        }
    }
    // An HTTP/1.1 request without Host is refused (RFC 9112, 3.2).
    if (hosts == 0 && request.minorVersion == 1) return BAD_REQUEST
    // The body's length (RFC 9112, 6.3). Chunked must be the last coding, and is the only one served (6.1). With
    // Content-Length too, or in HTTP/1.0, the framing could be read two ways: refused, so that it never is (11.2).
    val chunked = codings != 0
    if (chunked) {
        if (codings and CHUNKED_LAST == 0 || codings and CHUNKED_TWICE != 0) return BAD_REQUEST
        if (contentLength >= 0 || request.minorVersion == 0) return BAD_REQUEST
        if (codings and OTHER_CODING != 0) return NOT_IMPLEMENTED
    }
    request.headerCount = count
    request.chunked = chunked
    request.contentLength = if (chunked) -1 else maxOf(contentLength, 0)
    request.hasBody = chunked || contentLength > 0
    // An expectation in HTTP/1.0 is ignored (RFC 9110, 10.1.1).
    request.expectContinue = expect && request.minorVersion == 1
    request.keepAlive = keepAlive && !close
    return (p - address).toInt()
}

// The loops over bytes of a class, each a function of its own: HotSpot compiles one whole even where it is called from
// a parse that has used up its budget for inlining, which every read of memory takes a large part of.

/** Where the bytes from [from] to [end] stop being tchars. */
private fun tcharsEnd(from: Long, end: Long): Long {
    var p = from
    while (p < end && isTchar(getByte(p))) p++
    return p
}

/** Where the request target from [from] to [end] stops: at a byte up to SP, or DEL. */
private fun targetEnd(from: Long, end: Long): Long {
    var p = from
    while (end - p >= 8) {
        val stops = targetStops(getLong(p))
        if (stops != 0L) return p + (stops.countTrailingZeroBits() ushr 3)
        p += 8
    }
    while (p < end) {
        val b = getByte(p).toInt() and 0xFF
        if (b <= 0x20 || b == 0x7F) break
        p++
    }
    return p
}

/** Where the bytes from [from] to [end] stop being a field value's. */
private fun fieldBytesEnd(from: Long, end: Long): Long {
    var p = from
    while (end - p >= 8) {
        val stops = controls(getLong(p))
        if (stops == 0L) {
            p += 8
            continue
        }
        p += stops.countTrailingZeroBits() ushr 3
        if (getByte(p) != HTAB) return p
        p++
    }
    while (p < end && isFieldByte(getByte(p))) p++
    return p
}

/** Whether the bytes from [from] to [end] are all a Host's: eight a read, the last eight overlapping the others. */
private fun hostBytes(from: Long, end: Long): Boolean {
    var p = from
    if (end - p < 8) {
        while (p < end) if (!isHostByte(getByte(p++))) return false
        return true
    }
    while (end - p > 8) {
        if (!hostWord(getLong(p))) return false
        p += 8
    }
    return hostWord(getLong(end - 8))
}

private fun hostWord(w: Long): Boolean {
    var shift = 0
    while (shift < 64) {
        if (!isHostByte((w ushr shift).toByte())) return false
        shift += 8
    }
    return true
}

// What the Transfer-Encoding lines list, in their order.
private const val TRANSFER = 1
private const val CHUNKED_LAST = 2
private const val CHUNKED_TWICE = 4
private const val OTHER_CODING = 8
private const val CHUNKED_SEEN = 16

private fun transferCodings(request: HttpRequest, start: Int, length: Int, codings: Int): Int {
    var seen = codings
    var i = start
    val end = start + length
    while (i < end) {
        val b = getByte(request.base + i)
        if (b == SP || b == HTAB || b == ','.code.toByte()) {
            i++
            continue
        }
        var j = i
        while (j < end && getByte(request.base + j) != ','.code.toByte()) j++
        var k = j
        while (k > i && (getByte(request.base + k - 1) == SP || getByte(request.base + k - 1) == HTAB)) k--
        seen = if (request.equalsIgnoreCaseAt(i, k - i, CHUNKED)) {
            (if (seen and CHUNKED_SEEN != 0) seen or CHUNKED_TWICE else seen) or CHUNKED_SEEN or CHUNKED_LAST
        } else (seen or OTHER_CODING) and CHUNKED_LAST.inv()
        i = j
    }
    return seen
}

/** The [length] digits at [at] as a number, or -1: also for more than 18 of them. */
private fun decimal(at: Long, length: Int): Long {
    if (length == 0 || length > 18) return -1
    var value = 0L
    for (i in 0 until length) {
        val d = getByte(at + i) - '0'.code.toByte()
        if (d !in 0..9) return -1
        value = value * 10 + d
    }
    return value
}

/**
 * The size of a chunk from its line, `chunk-size [ chunk-ext ]` without CRLF, at [at] (RFC 9112, 7.1), or -1 when the
 * line is malformed or the size is above 2^60. The extensions are checked and ignored.
 */
internal fun chunkSize(at: Long, length: Int): Long {
    var p = 0
    var size = 0L
    while (p < length) {
        val d = hex(getByte(at + p))
        if (d < 0) break
        // Checked before the shift too, which would overflow otherwise.
        if (size > (1L shl 56)) return -1
        size = size * 16 + d
        if (size > (1L shl 60)) return -1
        p++
    }
    if (p == 0) return -1
    // chunk-ext = *( BWS ";" BWS chunk-ext-name [ BWS "=" BWS chunk-ext-val ] )
    while (p < length) {
        p = whitespace(at, p, length)
        if (p == length || getByte(at + p) != ';'.code.toByte()) return -1
        p = whitespace(at, p + 1, length)
        val name = p
        while (p < length && isTchar(getByte(at + p))) p++
        if (p == name) return -1
        val afterName = whitespace(at, p, length)
        if (afterName == length || getByte(at + afterName) != '='.code.toByte()) continue
        p = whitespace(at, afterName + 1, length)
        p = if (p < length && getByte(at + p) == '"'.code.toByte()) quotedString(at, p, length) else {
            val value = p
            while (p < length && isTchar(getByte(at + p))) p++
            if (p == value) -1 else p
        }
        if (p < 0) return -1
    }
    return size
}

private fun hex(b: Byte): Int = when (b.toInt()) {
    in '0'.code..'9'.code -> b - '0'.code.toByte()
    in 'a'.code..'f'.code -> b - 'a'.code.toByte() + 10
    in 'A'.code..'F'.code -> b - 'A'.code.toByte() + 10
    else -> -1
}

private fun whitespace(at: Long, from: Int, length: Int): Int {
    var p = from
    while (p < length && (getByte(at + p) == SP || getByte(at + p) == HTAB)) p++
    return p
}

// quoted-string (RFC 9110, 5.6.4) from its DQUOTE at [from]: where it ends, or -1.
private fun quotedString(at: Long, from: Int, length: Int): Int {
    var p = from + 1
    while (p < length) {
        val b = getByte(at + p).toInt() and 0xFF
        when {
            b == '"'.code -> return p + 1
            b == '\\'.code -> {
                if (p + 1 == length) return -1
                val c = getByte(at + p + 1).toInt() and 0xFF
                if (c != HTAB.toInt() && c < 0x20 || c == 0x7F) return -1
                p += 2
            }
            b == HTAB.toInt() || b == SP.toInt() || b == 0x21 || b in 0x23..0x5B || b in 0x5D..0x7E || b >= 0x80 -> p++
            else -> return -1
        }
    }
    return -1
}

/** Whether the [length] bytes at [at] are a field line without CRLF (RFC 9112, 5), as a trailer's is. */
internal fun fieldLine(at: Long, length: Int): Boolean {
    var p = 0
    while (p < length && isTchar(getByte(at + p))) p++
    if (p == 0 || p == length || getByte(at + p) != COLON) return false
    for (i in p + 1 until length) if (!isFieldByte(getByte(at + i))) return false
    return true
}

private val CONNECT = "CONNECT".encodeToByteArray()

/**
 * Whether the target in `[start, end)` has one of the forms of RFC 9112, 3.2, which an invalid request line is
 * refused for (RFC 9112, 3): origin-form starts with `/`, asterisk-form is `*`, absolute-form starts with a scheme and
 * `:` (RFC 3986, 3.1), and authority-form is CONNECT's. Its other bytes are taken as they are, as Go takes them.
 */
private fun hasTargetForm(start: Long, end: Long, request: HttpRequest): Boolean {
    val first = getByte(start).toInt()
    if (first == '/'.code) return true
    if (first == '*'.code) return end - start == 1L
    if (request.equalsAt(request.methodStart, request.methodLength, CONNECT)) return true
    if (first !in 'a'.code..'z'.code && first !in 'A'.code..'Z'.code) return false
    var p = start + 1
    while (p < end) {
        val b = getByte(p).toInt()
        if (b == ':'.code) return true
        val schemeByte = b in 'a'.code..'z'.code || b in 'A'.code..'Z'.code || b in '0'.code..'9'.code ||
            b == '+'.code || b == '-'.code || b == '.'.code
        if (!schemeByte) return false
        p++
    }
    return false
}

// Little-endian: "HTTP/1." as the seven low bytes of a long, CRLF as a short, "host" as an int.
private const val HTTP_1_ = 0x002E_312F_5054_5448L
private const val CRLF: Short = 0x0A0D
private const val HOST = 0x7473_6F68

private val VERSION = "HTTP/1.".encodeToByteArray()

private fun prefixOfVersion(p: Long, end: Long): Boolean {
    var i = 0
    while (p + i < end && i < VERSION.size) {
        if (getByte(p + i) != VERSION[i]) return false
        i++
    }
    return true
}
