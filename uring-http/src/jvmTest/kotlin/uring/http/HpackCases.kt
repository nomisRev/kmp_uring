package uring.http

import java.io.File
import kotlin.system.exitProcess
import uring.NativeMemory
import uring.copyFromNative
import uring.copyToNative

// The stories of hpack-test-case (github.com/http2jp/hpack-test-case): header blocks that the encoders of other HPACK
// implementations made from real requests and responses, and the fields each decodes to. The blocks of a story share
// one dynamic table. A story is skipped when it has no blocks, or a table larger than the server's
// SETTINGS_HEADER_TABLE_SIZE of 4096, which it never raises. Blocks with more fields than a request may have decode
// still, and are counted apart: the server answers them with 431. Run by scripts/hpack-test-case.sh.
fun main(args: Array<String>) {
    val root = File(args.single())
    var failures = 0
    for (dir in root.listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }) {
        val stories = dir.listFiles { f -> f.name.matches(Regex("story_\\d+\\.json")) }!!.sortedBy { it.name }
        if (stories.isEmpty()) continue
        var blocks = 0
        var tooLarge = 0
        val skipped = mutableSetOf<String>()
        for (story in stories) {
            @Suppress("UNCHECKED_CAST")
            val cases = (Json(story.readText()).value() as Map<String, Any?>)["cases"] as List<Map<String, Any?>>
            val tables = cases.mapNotNull { (it["header_table_size"] as Double?)?.toInt() }
            when {
                cases.any { it["wire"] == null } -> { skipped += "without blocks"; continue }
                tables.any { it > 4096 } -> { skipped += "a table of ${tables.max()}"; continue }
            }
            val decoder = HpackDecoder()
            val fields = HeaderList()
            try {
                for (case in cases) {
                    val wire = (case["wire"] as String).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    @Suppress("UNCHECKED_CAST")
                    val expected = (case["headers"] as List<Map<String, String>>).map { it.entries.single().toPair() }
                    val where = "${dir.name}/${story.name} #${(case["seqno"] as Double).toInt()}"
                    val address = NativeMemory.allocate(maxOf(wire.size, 1).toLong())
                    try {
                        copyToNative(wire, 0, address, wire.size)
                        blocks++
                        if (!decoder.decode(address, wire.size, fields)) {
                            println("$where: not decoded")
                            failures++
                            break
                        }
                    } finally {
                        NativeMemory.free(address, maxOf(wire.size, 1).toLong())
                    }
                    if (fields.tooLarge) {
                        check(expected.size > HeaderList.MAX_FIELDS ||
                            expected.sumOf { it.first.encodeToByteArray().size + it.second.encodeToByteArray().size } > MAX_HEAD
                        ) { "$where: too large with ${expected.size} fields" }
                        tooLarge++
                        continue
                    }
                    val decoded = (0 until fields.count).map {
                        text(fields.base + fields.nameStart(it), fields.nameLength(it)) to
                            text(fields.base + fields.valueStart(it), fields.valueLength(it))
                    }
                    if (decoded != expected) {
                        val at = decoded.indices.firstOrNull { decoded[it] != expected.getOrNull(it) } ?: decoded.size
                        println("$where: field $at is ${decoded.getOrNull(at)}, not ${expected.getOrNull(at)}")
                        failures++
                        break
                    }
                }
            } finally {
                fields.free()
            }
        }
        println("${dir.name}: $blocks blocks" + (if (tooLarge > 0) ", $tooLarge of them over the limits" else "") +
            (if (skipped.isEmpty()) "" else ", skipped: ${skipped.joinToString()}"))
    }
    if (failures > 0) {
        println("$failures stories failed")
        exitProcess(1)
    }
    println("hpack-test-case passed")
}

private fun text(address: Long, length: Int) = ByteArray(length).also { copyFromNative(address, it, 0, length) }.decodeToString()

// Enough JSON for the stories: objects, arrays, strings, numbers and literals.
private class Json(private val s: String) {
    private var i = 0

    fun value(): Any? {
        space()
        return when (s[i]) {
            '{' -> {
                i++
                val map = LinkedHashMap<String, Any?>()
                space()
                if (s[i] == '}') i++ else while (true) {
                    space()
                    val key = string()
                    space()
                    expect(':')
                    map[key] = value()
                    space()
                    if (s[i++] == '}') break
                }
                map
            }
            '[' -> {
                i++
                val list = ArrayList<Any?>()
                space()
                if (s[i] == ']') i++ else while (true) {
                    list += value()
                    space()
                    if (s[i++] == ']') break
                }
                list
            }
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> {
                val start = i
                while (i < s.length && s[i] in "+-.0123456789eE") i++
                s.substring(start, i).toDouble()
            }
        }
    }

    private fun string(): String {
        expect('"')
        val out = StringBuilder()
        while (true) {
            val c = s[i++]
            when (c) {
                '"' -> return out.toString()
                '\\' -> when (val e = s[i++]) {
                    'u' -> { out.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    else -> out.append(e)
                }
                else -> out.append(c)
            }
        }
    }

    private fun literal(word: String, value: Any?): Any? {
        check(s.startsWith(word, i)) { "JSON at $i" }
        i += word.length
        return value
    }

    private fun expect(c: Char) {
        check(s[i++] == c) { "JSON at ${i - 1}: expected $c" }
    }

    private fun space() {
        while (i < s.length && s[i].isWhitespace()) i++
    }
}
