package uring.http.fuzz

import com.code_intelligence.jazzer.api.FuzzedDataProvider
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import uring.NativeMemory
import uring.copyFromNative
import uring.copyToNative
import uring.http.HeaderList
import uring.http.HpackDecoder

private const val SIZE = 1 shl 16

/**
 * Header blocks that share a dynamic table, decoded by the server's decoder and by the JDK's (in its HTTP client), which
 * must agree on whether each is valid and on its fields. Where only the server's refuses a block, the block must break
 * a rule of RFC 7541 that the JDK's does not keep, which [stricter] finds from the block's structure alone.
 */
object HpackFuzz {
    private val input = NativeMemory.allocate(SIZE.toLong())
    private val fields = HeaderList()

    @JvmStatic
    fun fuzzerTestOneInput(data: FuzzedDataProvider) {
        val ours = HpackDecoder()
        val theirs = JdkDecoder()
        val blocks = data.consumeInt(1, 4)
        for (b in 0 until blocks) {
            val bytes = if (b == blocks - 1) data.consumeRemainingAsBytes() else data.consumeBytes(data.consumeInt(0, 512))
            val n = minOf(bytes.size, SIZE)
            copyToNative(bytes, 0, input, n)
            val valid = within(input, n) { ours.decode(input, n, fields) }
            val expected = theirs.decode(bytes, n)
            // The JDK's table broke, and its decoder cannot go on: see [JdkDecoder.broken].
            if (theirs.broken) return
            if (valid != (expected != null)) {
                if (!valid && stricter(bytes, n) != null) return
                throw AssertionError(
                    "block $b of ${hex(bytes, n)}: the server's decoder ${if (valid) "takes" else "refuses"} it, " +
                        "the JDK's ${if (expected != null) "decodes $expected" else "refuses it: ${theirs.refusal}"}"
                )
            }
            if (!valid) return
            if (fields.tooLarge) continue
            val decoded = (0 until fields.count).map {
                latin1(fields.base + fields.nameStart(it), fields.nameLength(it)) to
                    latin1(fields.base + fields.valueStart(it), fields.valueLength(it))
            }
            check(decoded == expected) { "block $b of ${hex(bytes, n)}: $decoded, the JDK's $expected" }
        }
    }

    private fun latin1(address: Long, length: Int) =
        String(ByteArray(length).also { copyFromNative(address, it, 0, length) }, Charsets.ISO_8859_1)
}

/**
 * The rule of RFC 7541 that [block] breaks and the JDK's decoder lets pass, if any: a size update after a field (4.2), a
 * Huffman string whose padding is longer than 7 bits or not the start of EOS (5.2), which then does not encode back to
 * itself, or an integer longer than the server's decoder takes (5.1 lets a decoder have such a limit).
 */
private fun stricter(block: ByteArray, n: Int): String? {
    var at = 0
    var fields = false
    var reason: String? = null
    fun integer(prefix: Int): Long {
        val max = (1 shl prefix) - 1
        var value = (block[at++].toLong() and 0xFF) and max.toLong()
        if (value < max) return value
        var octets = 0
        while (at < n) {
            val b = block[at++].toInt() and 0xFF
            octets++
            if (octets > 4) reason = reason ?: "an integer longer than the server's limit"
            if (octets <= 8) value += (b and 0x7F).toLong() shl (7 * (octets - 1))
            if (b and 0x80 == 0) break
        }
        return value
    }
    fun string() {
        if (at >= n) return
        val huffman = block[at].toInt() and 0x80 != 0
        val length = integer(7).coerceAtMost((n - at).toLong()).toInt()
        if (huffman && !JdkHuffman.canonical(block.copyOfRange(at, at + length))) reason = reason ?: "Huffman padding"
        at += length
    }
    while (at < n && reason == null) {
        val b = block[at].toInt() and 0xFF
        when {
            b and 0x80 != 0 -> integer(7)
            b and 0xE0 == 0x20 -> {
                if (fields) reason = "a size update after a field"
                integer(5)
                continue
            }
            else -> {
                if (integer(if (b and 0x40 != 0) 6 else 4) == 0L) string()
                string()
            }
        }
        fields = true
    }
    return reason
}

/** The JDK's Huffman code, `QuickHuffman`, through reflection: run with its package open. */
private object JdkHuffman {
    private val reader = Class.forName("jdk.internal.net.http.hpack.QuickHuffman\$Reader").getDeclaredConstructor()
        .apply { isAccessible = true }
    private val writer = Class.forName("jdk.internal.net.http.hpack.QuickHuffman\$Writer").getDeclaredConstructor()
        .apply { isAccessible = true }
    private val read = Class.forName("jdk.internal.net.http.hpack.Huffman\$Reader")
        .getMethod("read", ByteBuffer::class.java, Appendable::class.java, Boolean::class.javaPrimitiveType)
    private val writerType = Class.forName("jdk.internal.net.http.hpack.Huffman\$Writer")
    private val from = writerType.getMethod("from", CharSequence::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    private val write = writerType.getMethod("write", ByteBuffer::class.java)
    private val lengthOf = writerType.getMethod("lengthOf", CharSequence::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)

    /** Whether [bytes] are what Huffman coding gives for what they decode to: valid, padding included. */
    fun canonical(bytes: ByteArray): Boolean {
        val text = StringBuilder()
        try {
            read.invoke(reader.newInstance(), ByteBuffer.wrap(bytes), text, true)
        } catch (_: InvocationTargetException) {
            return false
        }
        val w = writer.newInstance()
        val length = lengthOf.invoke(w, text, 0, text.length) as Int
        if (length != bytes.size) return false
        val out = ByteBuffer.allocate(length)
        from.invoke(w, text, 0, text.length)
        write.invoke(w, out)
        return out.array().contentEquals(bytes)
    }
}

internal fun hex(bytes: ByteArray, n: Int = bytes.size) = bytes.take(n).joinToString("") { "%02x".format(it) }

/** The JDK's HPACK decoder, `jdk.internal.net.http.hpack.Decoder`, through reflection: run with its package exported. */
internal class JdkDecoder {
    private val decoder = DECODER.getConstructor(Int::class.java).newInstance(4096)
    private var fields = ArrayList<Pair<String, String>>()

    var refusal: Throwable? = null
        private set

    /**
     * Whether the JDK's decoder failed on its own fault, not the block's. Its `SimpleHeaderTable` shrinks its ring of
     * entries to as many as fit in the new size at the least, `size / 32`: when a size update leaves room for just the
     * entries it holds, the ring is full, its tail is left one past its end, and the next entry the block adds after
     * evicting (4.4) is put there, out of its bounds. A valid block, such as two entries of 32 octets, a size update to
     * 67 and an entry of 36, fails with ArrayIndexOutOfBoundsException. The failure is told by where it was thrown, so
     * the JVM must keep the stack traces of exceptions it throws often (-XX:-OmitStackTraceInFastThrow): without, after
     * some thousands it throws one without a trace, and this is false.
     */
    val broken: Boolean
        get() = refusal.let {
            it is IndexOutOfBoundsException &&
                it.stackTrace.firstOrNull()?.className == "jdk.internal.net.http.hpack.SimpleHeaderTable\$CircularBuffer"
        }

    private val callback = Proxy.newProxyInstance(JdkDecoder::class.java.classLoader, arrayOf(CALLBACK)) { proxy, method, args ->
        when {
            method.name == "onDecoded" && method.parameterCount == 2 -> {
                fields += args[0].toString() to args[1].toString()
                null
            }
            method.isDefault -> InvocationHandler.invokeDefault(proxy, method, *(args ?: emptyArray()))
            method.name == "hashCode" -> System.identityHashCode(proxy)
            method.name == "equals" -> proxy === args[0]
            method.name == "toString" -> "callback"
            else -> null
        }
    }

    /** The fields of the block, or null when the JDK's decoder refuses it, as it then does all after it. */
    fun decode(bytes: ByteArray, n: Int): List<Pair<String, String>>? {
        fields = ArrayList()
        refusal = null
        return try {
            DECODE.invoke(decoder, ByteBuffer.wrap(bytes, 0, n), true, callback)
            fields
        } catch (e: InvocationTargetException) {
            refusal = e.cause
            null
        }
    }

    private companion object {
        val DECODER: Class<*> = Class.forName("jdk.internal.net.http.hpack.Decoder")
        val CALLBACK: Class<*> = Class.forName("jdk.internal.net.http.hpack.DecodingCallback")
        val DECODE = DECODER.getMethod("decode", ByteBuffer::class.java, Boolean::class.javaPrimitiveType, CALLBACK)
    }
}
