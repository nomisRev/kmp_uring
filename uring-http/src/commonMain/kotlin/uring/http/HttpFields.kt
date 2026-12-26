package uring.http

import uring.getByte
import uring.getLong

/**
 * Fields of a response: header fields of its own, or the trailer fields that end a streamed one (RFC 9110, 5 and 6.5).
 * Names and values are bytes, as a Content-Type is, and are checked as they are added. A name is a token in lower
 * case, as HTTP/2 needs (RFC 9113, 8.2.1), and not one that the server writes itself or that belongs to a connection
 * and not to a response: Content-Length, Content-Type (a parameter of its own), Date, Transfer-Encoding, Connection,
 * Keep-Alive, Proxy-Connection, Upgrade and TE. A value is visible characters, with spaces and tabs only inside it:
 * no CR, LF or NUL (RFC 9110, 5.5).
 *
 * The arrays are kept, not copied, and must not change once added. Fields that do not change can be built once and
 * shared by the handlers of every thread, while nothing adds to them; others can be [clear]ed and filled again for
 * each response, by one connection at a time. Either way a response allocates nothing for them.
 */
class HttpFields {
    private var names = arrayOfNulls<ByteArray>(8)
    private var values = arrayOfNulls<ByteArray>(8)

    /** How many fields there are. */
    var size: Int = 0
        private set

    /** Adds the field [name]: [value], after those added before it. */
    fun add(name: ByteArray, value: ByteArray): HttpFields {
        require(name.isNotEmpty() && name.all { isTchar(it) && it !in 'A'.code.toByte()..'Z'.code.toByte() }) {
            "A field name is a token in lower case: ${name.decodeToString()}"
        }
        require(FORBIDDEN.none { it.contentEquals(name) }) { "The server writes ${name.decodeToString()} itself, or it is not a response's" }
        require(fieldValueValid(value)) { "A field value of visible characters, spaces and tabs inside: ${value.decodeToString()}" }
        if (size == names.size) {
            names = names.copyOf(2 * size)
            values = values.copyOf(2 * size)
        }
        names[size] = name
        values[size] = value
        size++
        return this
    }

    /** Removes every field, keeping the room for them. */
    fun clear(): HttpFields {
        names.fill(null, 0, size)
        values.fill(null, 0, size)
        size = 0
        return this
    }

    internal fun name(i: Int): ByteArray = names[i]!!
    internal fun value(i: Int): ByteArray = values[i]!!

    /** The length of the fields as HTTP/1.1 field lines, `name: value` and CRLF each. */
    internal fun lineLength(): Long {
        var n = 0L
        for (i in 0 until size) n += names[i]!!.size + values[i]!!.size + 4
        return n
    }

    private companion object {
        val FORBIDDEN = listOf(
            "content-length", "content-type", "date", "transfer-encoding", "connection", "keep-alive", "proxy-connection",
            "upgrade", "te",
        ).map { it.encodeToByteArray() }
    }
}

/** Whether [value] is a field value: visible characters, with spaces and tabs only inside it (RFC 9110, 5.5). */
internal fun fieldValueValid(value: ByteArray): Boolean {
    if (value.isEmpty()) return true
    if (blank(value[0]) || blank(value[value.size - 1])) return false
    var i = 0
    while (i < value.size) if (!isFieldByte(value[i++])) return false
    return true
}

/**
 * Whether the [length] bytes at [at] are a field value, as [fieldValueValid] checks one: eight a read, the last eight
 * overlapping the others, and a byte at a time when they are fewer or hold a control, which may be HTAB.
 */
internal fun fieldValueAt(at: Long, length: Int): Boolean {
    if (length == 0) return true
    if (blank(getByte(at)) || blank(getByte(at + length - 1))) return false
    if (length >= 8) {
        var found = controls(getLong(at + length - 8))
        var i = 0
        while (length - i > 8) {
            found = found or controls(getLong(at + i))
            i += 8
        }
        if (found == 0L) return true
    }
    var i = 0
    while (i < length) if (!isFieldByte(getByte(at + i++))) return false
    return true
}

private fun blank(b: Byte) = b == ' '.code.toByte() || b == '\t'.code.toByte()
