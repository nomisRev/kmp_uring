package kronos.glyph11

// Glyph11's one platform function, a little-endian word read; Wasm has no unaligned read of a GC array.
@Suppress("NOTHING_TO_INLINE")
internal actual inline fun wordAt(a: ByteArray, at: Int): Long {
    var w = 0L
    for (i in 7 downTo 0) w = (w shl 8) or (a[at + i].toLong() and 0xFF)
    return w
}
