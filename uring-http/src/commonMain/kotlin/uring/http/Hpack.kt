package uring.http

import uring.NativeMemory
import uring.copyFromNative
import uring.copyToNative
import uring.getByte

// HPACK (RFC 7541): the decoder of the header blocks a client sends, and the few representations a response needs.

// The static table (Appendix A): entry i has its name at 2 * (i - 1) and its value after it.
private val STATIC = arrayOf(
    ":authority", "", ":method", "GET", ":method", "POST", ":path", "/", ":path", "/index.html", ":scheme", "http",
    ":scheme", "https", ":status", "200", ":status", "204", ":status", "206", ":status", "304", ":status", "400",
    ":status", "404", ":status", "500", "accept-charset", "", "accept-encoding", "gzip, deflate", "accept-language", "",
    "accept-ranges", "", "accept", "", "access-control-allow-origin", "", "age", "", "allow", "", "authorization", "",
    "cache-control", "", "content-disposition", "", "content-encoding", "", "content-language", "", "content-length", "",
    "content-location", "", "content-range", "", "content-type", "", "cookie", "", "date", "", "etag", "", "expect", "",
    "expires", "", "from", "", "host", "", "if-match", "", "if-modified-since", "", "if-none-match", "", "if-range", "",
    "if-unmodified-since", "", "last-modified", "", "link", "", "location", "", "max-forwards", "", "proxy-authenticate", "",
    "proxy-authorization", "", "range", "", "referer", "", "refresh", "", "retry-after", "", "server", "", "set-cookie", "",
    "strict-transport-security", "", "transfer-encoding", "", "user-agent", "", "vary", "", "via", "", "www-authenticate", "",
).map { it.encodeToByteArray() }

private const val STATIC_ENTRIES = 61
internal const val CONTENT_LENGTH_INDEX = 28
internal const val CONTENT_TYPE_INDEX = 31
internal const val DATE_INDEX = 33
internal const val STATUS_INDEX = 8

// The Huffman code (Appendix B). It is canonical, so the length of each symbol's code defines it; 256 is EOS.
private val LENGTHS = intArrayOf(
    13, 23, 28, 28, 28, 28, 28, 28, 28, 24, 30, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 28,
    6, 10, 10, 12, 13, 6, 8, 11, 10, 10, 8, 11, 8, 6, 6, 6, 5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 7, 8, 15, 6, 12, 10,
    13, 6, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 8, 7, 8, 13, 19, 13, 14, 6,
    15, 5, 6, 5, 6, 5, 6, 6, 6, 5, 7, 7, 6, 6, 6, 5, 6, 7, 6, 5, 5, 6, 7, 7, 7, 7, 7, 15, 11, 14, 13, 28,
    20, 22, 20, 20, 22, 22, 22, 23, 22, 23, 23, 23, 23, 23, 24, 23, 24, 24, 22, 23, 24, 23, 23, 23, 23, 21, 22, 23, 22, 23, 23, 24,
    22, 21, 20, 22, 22, 23, 23, 21, 23, 22, 22, 24, 21, 22, 23, 23, 21, 21, 22, 21, 23, 22, 23, 23, 20, 22, 22, 22, 23, 22, 22, 23,
    26, 26, 20, 19, 22, 23, 22, 25, 26, 26, 26, 27, 27, 26, 24, 25, 19, 21, 26, 27, 27, 26, 27, 24, 21, 21, 26, 26, 28, 27, 27, 27,
    20, 24, 20, 21, 22, 21, 21, 23, 22, 22, 25, 25, 24, 24, 26, 23, 26, 27, 26, 26, 27, 27, 27, 27, 27, 28, 27, 27, 27, 27, 27, 26,
    30,
)
private const val EOS = 256

// The decoding tree: node n has its child for a 0 bit at 2n and for a 1 bit at 2n + 1. A child below 0 is the leaf of
// symbol -child - 1. The code is complete, so every child is set.
private val TREE = IntArray(2 * EOS).also { tree ->
    var code = 0L
    var length = 0
    var nodes = 1
    for (symbol in (0..EOS).sortedWith(compareBy({ LENGTHS[it] }, { it }))) {
        code = code shl (LENGTHS[symbol] - length)
        length = LENGTHS[symbol]
        var node = 0
        for (bit in length - 1 downTo 1) {
            val child = 2 * node + ((code ushr bit) and 1).toInt()
            if (tree[child] == 0) tree[child] = nodes++
            node = tree[child]
        }
        tree[2 * node + (code and 1).toInt()] = -symbol - 1
        code++
    }
}

/**
 * Decodes the Huffman-coded [length] bytes at [src] into [dst], which holds at least `length * 8 / 5` bytes: the decoded
 * length, or -1 when they hold EOS or end in more than 7 bits, or in bits that are not the start of EOS (5.2).
 */
internal fun huffmanDecode(src: Long, length: Int, dst: ByteArray): Int {
    var n = 0
    var node = 0
    var bits = 0
    var ones = true
    for (i in 0 until length) {
        val b = getByte(src + i).toInt()
        for (shift in 7 downTo 0) {
            val bit = (b ushr shift) and 1
            val next = TREE[2 * node + bit]
            if (next < 0) {
                if (next == -EOS - 1) return -1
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
    return if (bits <= 7 && ones) n else -1
}

/**
 * Decoded header fields. Their bytes lie in native memory at [base], so that an [HttpRequest] can read them in place;
 * a field that does not fit marks the list [tooLarge] instead.
 */
internal class HeaderList {
    val base: Long = NativeMemory.allocate(MAX_HEAD.toLong())
    var length = 0
        private set
    var count = 0
        private set
    var tooLarge = false
        private set
    private val offsets = IntArray(4 * MAX_FIELDS)

    fun nameStart(i: Int) = offsets[4 * i]
    fun nameLength(i: Int) = offsets[4 * i + 1]
    fun valueStart(i: Int) = offsets[4 * i + 2]
    fun valueLength(i: Int) = offsets[4 * i + 3]

    fun clear() {
        length = 0
        count = 0
        tooLarge = false
    }

    fun add(name: ByteArray, nameLength: Int, value: ByteArray, valueLength: Int) {
        if (tooLarge || count == MAX_FIELDS || nameLength + valueLength > MAX_HEAD - length) {
            tooLarge = true
            return
        }
        offsets[4 * count] = append(name, nameLength)
        offsets[4 * count + 1] = nameLength
        offsets[4 * count + 2] = append(value, valueLength)
        offsets[4 * count + 3] = valueLength
        count++
    }

    /** Copies [bytes] behind the fields: their offset, or -1 when they do not fit. */
    fun append(bytes: ByteArray, size: Int = bytes.size): Int {
        if (size > MAX_HEAD - length) return -1
        copyToNative(bytes, 0, base + length, size)
        length += size
        return length - size
    }

    fun free() = NativeMemory.free(base, MAX_HEAD.toLong())

    companion object {
        /** The regular fields of a request, its four pseudo-header fields, and `host` from `:authority`. */
        const val MAX_FIELDS = MAX_HEADERS + 5
    }
}

/** The receiving end of one connection's header compression: its dynamic table (2.3.2). */
internal class HpackDecoder {
    // The server leaves SETTINGS_HEADER_TABLE_SIZE at its default, so a size update may not go above it (4.2).
    private var capacity = DEFAULT_TABLE_SIZE
    private var size = 0

    // The dynamic table as a ring, its newest entry at [first]. An entry takes at least 32 octets (4.1).
    private val names = arrayOfNulls<ByteArray>(DEFAULT_TABLE_SIZE / 32)
    private val values = arrayOfNulls<ByteArray>(DEFAULT_TABLE_SIZE / 32)
    private var first = 0
    private var entries = 0

    private var at = 0L
    private var end = 0L
    private var name = ByteArray(64)
    private var value = ByteArray(256)
    private var stringLength = 0

    /** The table's size in the sense of 4.1, for checks. */
    internal val tableSize: Int get() = size

    /** Decodes the block of [length] bytes at [block] into [fields]: false when it is not valid HPACK. */
    fun decode(block: Long, length: Int, fields: HeaderList): Boolean {
        at = block
        end = block + length
        fields.clear()
        // A size update may only start a block (4.2).
        var updates = true
        while (at < end) {
            val b = getByte(at).toInt() and 0xFF
            if (b and 0xE0 == 0x20) {
                if (!updates) return false
                val update = integer(5)
                if (update !in 0..DEFAULT_TABLE_SIZE) return false
                capacity = update
                evict(capacity)
                continue
            }
            updates = false
            val valid = when {
                b and 0x80 != 0 -> indexed(fields)
                b and 0x40 != 0 -> literal(6, fields, indexing = true)
                else -> literal(4, fields, indexing = false)
            }
            if (!valid) return false
        }
        return true
    }

    // 6.1
    private fun indexed(fields: HeaderList): Boolean {
        val index = integer(7)
        val name = name(index) ?: return false
        val value = value(index)!!
        fields.add(name, name.size, value, value.size)
        return true
    }

    // 6.2: with incremental indexing (6.2.1), and without (6.2.2) or never (6.2.3), which a server treats alike.
    private fun literal(prefix: Int, fields: HeaderList, indexing: Boolean): Boolean {
        val index = integer(prefix)
        if (index < 0) return false
        val fieldName: ByteArray
        val nameLength: Int
        if (index == 0) {
            name = string(name) ?: return false
            fieldName = name
            nameLength = stringLength
        } else {
            fieldName = name(index) ?: return false
            nameLength = fieldName.size
        }
        value = string(value) ?: return false
        fields.add(fieldName, nameLength, value, stringLength)
        if (indexing) insert(if (index == 0) fieldName.copyOf(nameLength) else fieldName, value.copyOf(stringLength))
        return true
    }

    private fun name(index: Int): ByteArray? = when {
        index in 1..STATIC_ENTRIES -> STATIC[2 * (index - 1)]
        index > STATIC_ENTRIES && index - STATIC_ENTRIES <= entries -> names[slot(index - STATIC_ENTRIES - 1)]
        else -> null
    }

    private fun value(index: Int): ByteArray? = when {
        index in 1..STATIC_ENTRIES -> STATIC[2 * (index - 1) + 1]
        index > STATIC_ENTRIES && index - STATIC_ENTRIES <= entries -> values[slot(index - STATIC_ENTRIES - 1)]
        else -> null
    }

    private fun slot(age: Int) = (first + age) % names.size

    // 4.4: an entry larger than the table empties it.
    private fun insert(name: ByteArray, value: ByteArray) {
        val entry = name.size + value.size + 32
        evict(capacity - entry)
        if (entry > capacity) return
        first = (first - 1 + names.size) % names.size
        names[first] = name
        values[first] = value
        entries++
        size += entry
    }

    private fun evict(target: Int) {
        while (entries > 0 && size > target) {
            val last = slot(entries - 1)
            size -= names[last]!!.size + values[last]!!.size + 32
            names[last] = null
            values[last] = null
            entries--
        }
    }

    // 5.1: an integer with a [prefix]-bit prefix, or -1 when it is cut off or needs more than 28 bits.
    private fun integer(prefix: Int): Int {
        val max = (1 shl prefix) - 1
        var value = getByte(at++).toInt() and max
        if (value < max) return value
        var shift = 0
        while (true) {
            if (at >= end || shift > 21) return -1
            val b = getByte(at++).toInt() and 0xFF
            value += (b and 0x7F) shl shift
            shift += 7
            if (b and 0x80 == 0) return value
        }
    }

    // 5.2: a string into [into], or into a larger array that replaces it. Its length is left in [stringLength].
    private fun string(into: ByteArray): ByteArray? {
        if (at >= end) return null
        val huffman = getByte(at).toInt() and 0x80 != 0
        val length = integer(7)
        if (length < 0 || length > end - at) return null
        val room = if (huffman) length * 8 / 5 + 1 else length
        val dst = if (into.size >= room) into else ByteArray(maxOf(room, 2 * into.size))
        if (huffman) {
            stringLength = huffmanDecode(at, length, dst)
            if (stringLength < 0) return null
        } else {
            copyFromNative(at, dst, 0, length)
            stringLength = length
        }
        at += length
        return dst
    }

    private companion object {
        const val DEFAULT_TABLE_SIZE = 4096
    }
}

/** Appends an integer with a [prefix]-bit prefix to [dst] at [at], its first byte carrying [flags] (5.1): the end. */
internal fun hpackInteger(dst: ByteArray, at: Int, prefix: Int, flags: Int, value: Int): Int {
    val max = (1 shl prefix) - 1
    if (value < max) {
        dst[at] = (flags or value).toByte()
        return at + 1
    }
    dst[at] = (flags or max).toByte()
    var rest = value - max
    var i = at + 1
    while (rest >= 0x80) {
        dst[i++] = ((rest and 0x7F) or 0x80).toByte()
        rest = rest ushr 7
    }
    dst[i++] = rest.toByte()
    return i
}

/**
 * Appends a field without indexing (6.2.2) whose name is static entry [nameIndex] and whose value is the [length]
 * bytes of [value], not Huffman-coded: the end. [dst] must have room for `length + 10` bytes.
 */
internal fun hpackLiteral(dst: ByteArray, at: Int, nameIndex: Int, value: ByteArray, length: Int = value.size): Int {
    var i = hpackInteger(dst, at, 4, 0, nameIndex)
    i = hpackInteger(dst, i, 7, 0, length)
    value.copyInto(dst, i, 0, length)
    return i + length
}

/**
 * Appends a field without indexing (6.2.2) whose name, [name], is not indexed either, and whose value is [value]: the
 * end. Neither is Huffman-coded. [dst] must have room for [hpackFieldRoom] bytes.
 */
internal fun hpackField(dst: ByteArray, at: Int, name: ByteArray, value: ByteArray): Int {
    var i = hpackInteger(dst, at, 4, 0, 0)
    i = hpackInteger(dst, i, 7, 0, name.size)
    name.copyInto(dst, i)
    i = hpackInteger(dst, i + name.size, 7, 0, value.size)
    value.copyInto(dst, i)
    return i + value.size
}

/** The most [hpackField] writes: its first byte and two lengths, each of up to 6 bytes for an Int, before the strings. */
internal fun hpackFieldRoom(name: ByteArray, value: ByteArray): Long = 13L + name.size + value.size

/** Appends a field without indexing whose name is static entry [nameIndex] and whose value is [value] in decimal. */
internal fun hpackNumber(dst: ByteArray, at: Int, nameIndex: Int, value: Long): Int {
    var digits = 1
    var v = value
    while (v >= 10) {
        v /= 10
        digits++
    }
    val start = hpackInteger(dst, at, 4, 0, nameIndex)
    dst[start] = digits.toByte()
    v = value
    for (i in digits downTo 1) {
        dst[start + i] = ('0'.code + v % 10).toByte()
        v /= 10
    }
    return start + 1 + digits
}
