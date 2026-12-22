package uring.http

import uring.getByte

// An HTTP/1.1 request head (RFC 9112, 2-5), parsed in native memory where it lies. The request keeps offsets from
// the head's address, so a head in a provided buffer is never copied.

@PublishedApi internal const val HEAD_INCOMPLETE = 0
internal const val BAD_REQUEST = -400
@PublishedApi internal const val HEADERS_TOO_LARGE = -431

private const val CR: Byte = 13
private const val LF: Byte = 10
private const val SP: Byte = 32
private const val HTAB: Byte = 9
private const val COLON: Byte = 58

// tchar (RFC 9110, 5.6.2).
private val TCHAR = BooleanArray(256).also { t ->
    for (c in '0'..'9') t[c.code] = true
    for (c in 'a'..'z') t[c.code] = true
    for (c in 'A'..'Z') t[c.code] = true
    for (c in "!#$%&'*+-.^_`|~") t[c.code] = true
}

// field-vchar, SP and HTAB (RFC 9110, 5.5): what a field value may hold, obs-text included.
private val FIELD = BooleanArray(256).also { t ->
    for (c in 0x21..0x7E) t[c] = true
    for (c in 0x80..0xFF) t[c] = true
    t[SP.toInt()] = true
    t[HTAB.toInt()] = true
}

// What Host may hold (RFC 9110, 7.2): the characters of uri-host and port (RFC 3986, 3.2.2), as Go checks them.
private val HOST = BooleanArray(256).also { t ->
    for (c in '0'..'9') t[c.code] = true
    for (c in 'a'..'z') t[c.code] = true
    for (c in 'A'..'Z') t[c.code] = true
    for (c in "-._~%!$&'()*+,;=:[]") t[c.code] = true
}

private val HOST_NAME = "host".encodeToByteArray()
private val CONTENT_LENGTH = "content-length".encodeToByteArray()
private val TRANSFER_ENCODING = "transfer-encoding".encodeToByteArray()
private val CONNECTION = "connection".encodeToByteArray()
private val CLOSE = "close".encodeToByteArray()
private val KEEP_ALIVE = "keep-alive".encodeToByteArray()

const val MAX_HEADERS = 64

class HttpRequest @PublishedApi internal constructor() {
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
    var hasBody = false
        internal set
    var keepAlive = true
        internal set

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

    internal fun equalsAt(start: Int, length: Int, expected: ByteArray): Boolean {
        if (length != expected.size) return false
        for (i in expected.indices) if (getByte(base + start + i) != expected[i]) return false
        return true
    }

    internal fun equalsIgnoreCaseAt(start: Int, length: Int, lowercase: ByteArray): Boolean {
        if (length != lowercase.size) return false
        for (i in lowercase.indices) {
            val b = getByte(base + start + i).toInt()
            if ((if (b in 'A'.code..'Z'.code) b + 32 else b) != lowercase[i].toInt()) return false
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
@PublishedApi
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
    while (p < end && TCHAR[getByte(p).toInt() and 0xFF]) p++
    if (p == end) return HEAD_INCOMPLETE
    if (p == method || getByte(p) != SP) return BAD_REQUEST
    request.methodStart = (method - address).toInt()
    request.methodLength = (p - method).toInt()
    p++
    val target = p
    while (p < end) {
        val b = getByte(p).toInt() and 0xFF
        if (b <= 0x20 || b == 0x7F) break
        p++
    }
    if (p == end) return HEAD_INCOMPLETE
    if (p == target || getByte(p) != SP) return BAD_REQUEST
    if (!hasTargetForm(target, p, request)) return BAD_REQUEST
    request.targetStart = (target - address).toInt()
    request.targetLength = (p - target).toInt()
    p++
    if (end - p < 10) return if (prefixOfVersion(p, end)) HEAD_INCOMPLETE else BAD_REQUEST
    if (getInt32(p) != HTTP_ || getByte(p + 4) != '/'.code.toByte() || getByte(p + 5) != '1'.code.toByte() ||
        getByte(p + 6) != '.'.code.toByte()
    ) return BAD_REQUEST
    request.minorVersion = when (getByte(p + 7)) {
        '0'.code.toByte() -> 0
        in '1'.code.toByte()..'9'.code.toByte() -> 1
        else -> return BAD_REQUEST
    }
    if (getByte(p + 8) != CR || getByte(p + 9) != LF) return BAD_REQUEST
    p += 10

    // *( field-line CRLF ) CRLF (RFC 9112, 5); obs-fold and bare LF are refused.
    var count = 0
    var hasBody = false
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
        while (p < end && TCHAR[getByte(p).toInt() and 0xFF]) p++
        if (p == end) return HEAD_INCOMPLETE
        if (p == name || getByte(p) != COLON) return BAD_REQUEST
        val nameLength = (p - name).toInt()
        p++
        while (p < end && (getByte(p) == SP || getByte(p) == HTAB)) p++
        val value = p
        while (p < end && FIELD[getByte(p).toInt() and 0xFF]) p++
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
            4 -> if (request.equalsIgnoreCaseAt(nameStart, nameLength, HOST_NAME)) {
                // One Host, whose value is a host and port or empty (RFC 9112, 3.2).
                if (++hosts > 1) return BAD_REQUEST
                for (i in 0 until valueLength) if (!HOST[getByte(value + i).toInt() and 0xFF]) return BAD_REQUEST
            }
            14 -> if (request.equalsIgnoreCaseAt(nameStart, nameLength, CONTENT_LENGTH) &&
                !(valueLength == 1 && getByte(value) == '0'.code.toByte())
            ) hasBody = true
            17 -> if (request.equalsIgnoreCaseAt(nameStart, nameLength, TRANSFER_ENCODING)) hasBody = true
            10 -> if (request.equalsIgnoreCaseAt(nameStart, nameLength, CONNECTION)) {
                // Several lines are one list (RFC 9110, 5.3), and `close` in it wins (RFC 9112, 9.3).
                if (request.listsToken(valueStart, valueLength, CLOSE)) close = true
                else if (request.listsToken(valueStart, valueLength, KEEP_ALIVE)) keepAlive = true
            }
        }
    }
    // An HTTP/1.1 request without Host is refused (RFC 9112, 3.2).
    if (hosts == 0 && request.minorVersion == 1) return BAD_REQUEST
    request.headerCount = count
    request.hasBody = hasBody
    request.keepAlive = keepAlive && !close
    return (p - address).toInt()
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

// "HTTP" as a little-endian int.
private const val HTTP_ = 0x50545448

private fun getInt32(p: Long): Int =
    (getByte(p).toInt() and 0xFF) or ((getByte(p + 1).toInt() and 0xFF) shl 8) or
        ((getByte(p + 2).toInt() and 0xFF) shl 16) or ((getByte(p + 3).toInt() and 0xFF) shl 24)

private val VERSION = "HTTP/1.".encodeToByteArray()

private fun prefixOfVersion(p: Long, end: Long): Boolean {
    var i = 0
    while (p + i < end && i < VERSION.size) {
        if (getByte(p + i) != VERSION[i]) return false
        i++
    }
    return true
}
