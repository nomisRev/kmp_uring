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
).map { it.encodeToByteArray() }.toTypedArray()

private const val STATIC_ENTRIES = 61

// What 8.2.1 of RFC 9113 says of a field's name and value, found once for each string: the name is one a regular field
// may have, the value is valid. HeaderList keeps it for each field; the decoder for each entry of its tables.
private const val REGULAR_NAME = 1
private const val VALID_VALUE = 2

private val STATIC_CHECKS = IntArray(STATIC_ENTRIES) {
    checksOf(STATIC[2 * it], STATIC[2 * it].size, STATIC[2 * it + 1], STATIC[2 * it + 1].size)
}
internal const val CONTENT_LENGTH_INDEX = 28
internal const val CONTENT_TYPE_INDEX = 31
internal const val DATE_INDEX = 33
internal const val STATUS_INDEX = 8

// The Huffman code (Appendix B). It is canonical, so the length of each symbol's code defines it; 256 is EOS.
internal val HUFFMAN_LENGTHS = intArrayOf(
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

// The decoder reads a byte at a time. Its state is the node of the code's tree it has reached: the bits read since
// the last symbol. Entry 256 * state + byte of [HUFFMAN_DECODE] holds the state after the byte in bits 0-7, the
// symbols the byte ends in bits 8-15 and 16-23, and their number in bits 24-25: at most 2, since no code is shorter
// than 5 bits. [HUFFMAN_ACCEPT] marks a state at which a string may end: at most 7 bits since the last symbol, all ones,
// which is the start of EOS (5.2). A byte that ends EOS holds [HUFFMAN_FAIL] alone.
private const val HUFFMAN_FAIL = 1 shl 26
private const val HUFFMAN_ACCEPT = 1 shl 27

private val HUFFMAN_DECODE = IntArray(256 * 256).also { table ->
    // The tree: node n has its child for a 0 bit at 2n and for a 1 bit at 2n + 1. A child below 0 is the leaf of
    // symbol -child - 1. The code is complete, so every child is set, and its 257 leaves leave 256 nodes.
    val tree = IntArray(2 * EOS)
    var code = 0L
    var length = 0
    var nodes = 1
    for (symbol in (0..EOS).sortedWith(compareBy({ HUFFMAN_LENGTHS[it] }, { it }))) {
        code = code shl (HUFFMAN_LENGTHS[symbol] - length)
        length = HUFFMAN_LENGTHS[symbol]
        var node = 0
        for (bit in length - 1 downTo 1) {
            val child = 2 * node + ((code ushr bit) and 1).toInt()
            if (tree[child] == 0) tree[child] = nodes++
            node = tree[child]
        }
        tree[2 * node + (code and 1).toInt()] = -symbol - 1
        code++
    }
    val accept = BooleanArray(EOS)
    var ones = 0
    repeat(8) {
        accept[ones] = true
        ones = tree[2 * ones + 1]
    }
    for (state in 0 until EOS) {
        for (byte in 0 until 256) {
            var node = state
            var entry = 0
            for (bit in 7 downTo 0) {
                val next = tree[2 * node + ((byte ushr bit) and 1)]
                if (next >= 0) {
                    node = next
                    continue
                }
                if (next == -EOS - 1) {
                    entry = HUFFMAN_FAIL
                    break
                }
                val count = (entry ushr 24) and 3
                entry = (entry or ((-next - 1) shl (8 + 8 * count))) + (1 shl 24)
                node = 0
            }
            table[256 * state + byte] =
                if (entry == HUFFMAN_FAIL) entry else entry or node or (if (accept[node]) HUFFMAN_ACCEPT else 0)
        }
    }
}

/**
 * Decodes the Huffman-coded [length] bytes at [src] into [dst], which holds at least `length * 8 / 5 + 1` bytes: the
 * decoded length, or -1 when they hold EOS or end in more than 7 bits, or in bits that are not the start of EOS (5.2).
 */
internal fun huffmanDecode(src: Long, length: Int, dst: ByteArray): Int {
    val table = HUFFMAN_DECODE
    var entry = HUFFMAN_ACCEPT
    var n = 0
    var i = 0
    while (i < length) {
        entry = table[((entry and 0xFF) shl 8) or (getByte(src + i).toInt() and 0xFF)]
        if (entry == HUFFMAN_FAIL) return -1
        // Both symbols, written whether the byte ends them or not, so that their number takes no branch: the second
        // lands at most at n + 1, below length * 8 / 5 + 1.
        dst[n] = (entry ushr 8).toByte()
        dst[n + 1] = (entry ushr 16).toByte()
        n += (entry ushr 24) and 3
        i++
    }
    return if (entry and HUFFMAN_ACCEPT != 0) n else -1
}

/**
 * Decoded header fields. Their bytes lie in native memory at [base], so that an [HttpRequest] can read them in place;
 * a field that does not fit marks the list [tooLarge] instead. With each field it keeps what 8.2.1 of RFC 9113 says of
 * its name and value, which the decoder found: see [nameRegular] and [valueValid].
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
    private val checks = IntArray(MAX_FIELDS)

    fun nameStart(i: Int) = offsets[4 * i]
    fun nameLength(i: Int) = offsets[4 * i + 1]
    fun valueStart(i: Int) = offsets[4 * i + 2]
    fun valueLength(i: Int) = offsets[4 * i + 3]

    /** Whether field [i]'s name is one a regular field may have: lowercase visible characters, without a colon. */
    fun nameRegular(i: Int) = checks[i] and REGULAR_NAME != 0

    /** Whether field [i]'s value has no NUL, CR or LF, and no whitespace at either end. */
    fun valueValid(i: Int) = checks[i] and VALID_VALUE != 0

    fun clear() {
        length = 0
        count = 0
        tooLarge = false
    }

    /** Adds a field, with [checks] of its name and value: see [nameRegular] and [valueValid]. */
    fun add(name: ByteArray, nameLength: Int, value: ByteArray, valueLength: Int, checks: Int) {
        if (tooLarge || count == MAX_FIELDS || nameLength + valueLength > MAX_HEAD - length) {
            tooLarge = true
            return
        }
        offsets[4 * count] = append(name, nameLength)
        offsets[4 * count + 1] = nameLength
        offsets[4 * count + 2] = append(value, valueLength)
        offsets[4 * count + 3] = valueLength
        this.checks[count] = checks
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

private fun checksOf(name: ByteArray, nameLength: Int, value: ByteArray, valueLength: Int) =
    (if (regularName(name, nameLength)) REGULAR_NAME else 0) or (if (validValue(value, valueLength)) VALID_VALUE else 0)

private fun regularName(name: ByteArray, length: Int): Boolean {
    if (length == 0) return false
    var i = 0
    while (i < length) {
        val b = name[i].toInt() and 0xFF
        if (b <= 0x20 || b in 0x41..0x5A || b >= 0x7F || b == ':'.code) return false
        i++
    }
    return true
}

private fun validValue(value: ByteArray, length: Int): Boolean {
    var i = 0
    while (i < length) {
        val b = value[i].toInt()
        if (b == 0 || b == '\n'.code || b == '\r'.code) return false
        i++
    }
    if (length == 0) return true
    val first = value[0].toInt()
    val last = value[length - 1].toInt()
    return first != ' '.code && first != '\t'.code && last != ' '.code && last != '\t'.code
}

/** The receiving end of one connection's header compression: its dynamic table (2.3.2). */
internal class HpackDecoder {
    // The server leaves SETTINGS_HEADER_TABLE_SIZE at its default, so a size update may not go above it (4.2).
    private var capacity = DEFAULT_TABLE_SIZE
    private var size = 0

    // The dynamic table as a ring, its newest entry at [first], with the checks of each. An entry takes at least 32
    // octets (4.1).
    private val names = arrayOfNulls<ByteArray>(DEFAULT_TABLE_SIZE / 32)
    private val values = arrayOfNulls<ByteArray>(DEFAULT_TABLE_SIZE / 32)
    private val checks = IntArray(DEFAULT_TABLE_SIZE / 32)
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
        fields.add(name, name.size, value, value.size, checksAt(index))
        return true
    }

    // 6.2: with incremental indexing (6.2.1), and without (6.2.2) or never (6.2.3), which a server treats alike.
    private fun literal(prefix: Int, fields: HeaderList, indexing: Boolean): Boolean {
        val index = integer(prefix)
        if (index < 0) return false
        val fieldName: ByteArray
        val nameLength: Int
        val nameRegular: Boolean
        if (index == 0) {
            name = string(name) ?: return false
            fieldName = name
            nameLength = stringLength
            nameRegular = regularName(fieldName, nameLength)
        } else {
            fieldName = name(index) ?: return false
            nameLength = fieldName.size
            nameRegular = checksAt(index) and REGULAR_NAME != 0
        }
        value = string(value) ?: return false
        val checks = (if (nameRegular) REGULAR_NAME else 0) or (if (validValue(value, stringLength)) VALID_VALUE else 0)
        fields.add(fieldName, nameLength, value, stringLength, checks)
        if (indexing) {
            insert(if (index == 0) fieldName.copyOf(nameLength) else fieldName, value.copyOf(stringLength), checks)
        }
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

    // The checks of entry [index], which [name] has found.
    private fun checksAt(index: Int): Int =
        if (index <= STATIC_ENTRIES) STATIC_CHECKS[index - 1] else checks[slot(index - STATIC_ENTRIES - 1)]

    private fun slot(age: Int) = (first + age) % names.size

    // 4.4: an entry larger than the table empties it.
    private fun insert(name: ByteArray, value: ByteArray, checks: Int) {
        val entry = name.size + value.size + 32
        evict(capacity - entry)
        if (entry > capacity) return
        first = (first - 1 + names.size) % names.size
        names[first] = name
        values[first] = value
        this.checks[first] = checks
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
