package bench

// The benchmark's workload, the same bytes as the Netty server writes:
//   GET /plaintext   200 text/plain "Hello, World!"
//   GET /users/42    200 application/json {"id":42,"name":"Ada"}, built per request
//   GET /users/<n>   404, empty
//   anything else    404, empty
// Shared as source by kronos-app and wasm-app; netty-app has its own copy in Netty's types.

@PublishedApi internal val PLAINTEXT = "/plaintext".encodeToByteArray()
@PublishedApi internal val USERS = "/users/".encodeToByteArray()

val PLAINTEXT_RESPONSE =
    "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 13\r\n\r\nHello, World!".encodeToByteArray()
val NOT_FOUND = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".encodeToByteArray()
val BAD_REQUEST = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()
val JSON_HEAD = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ".encodeToByteArray()
val CRLFCRLF = "\r\n\r\n".encodeToByteArray()

fun ByteArray.matches(start: Int, length: Int, expected: ByteArray, prefix: Boolean): Boolean {
    if (if (prefix) length < expected.size else length != expected.size) return false
    for (i in expected.indices) if (this[start + i] != expected[i]) return false
    return true
}

/** A signed 32-bit decimal, or null. */
fun ByteArray.parseInt(start: Int, length: Int): Int? {
    if (length == 0 || length > 11) return null
    var i = start
    val negative = this[i] == '-'.code.toByte()
    if (negative) i++
    if (i == start + length) return null
    var value = 0L
    while (i < start + length) {
        val d = this[i++] - '0'.code.toByte()
        if (d !in 0..9) return null
        value = value * 10 + d
    }
    if (negative) value = -value
    return if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else null
}

data class User(val id: Int, val name: String)

fun lookup(id: Int): User? = if (id == 42) User(42, "Ada") else null

/** Writes the response to the request whose path is `buffer[pathStart, pathStart + pathLength)`. */
inline fun respond(buffer: ByteArray, pathStart: Int, pathLength: Int, write: (ByteArray) -> Unit) {
    when {
        buffer.matches(pathStart, pathLength, PLAINTEXT, prefix = false) -> write(PLAINTEXT_RESPONSE)
        buffer.matches(pathStart, pathLength, USERS, prefix = true) -> {
            val id = buffer.parseInt(pathStart + USERS.size, pathLength - USERS.size)
            val user = id?.let(::lookup)
            if (user == null) write(NOT_FOUND)
            else {
                val body = "{\"id\":${user.id},\"name\":\"${user.name}\"}".encodeToByteArray()
                write(JSON_HEAD)
                write(body.size.toString().encodeToByteArray())
                write(CRLFCRLF)
                write(body)
            }
        }
        else -> write(NOT_FOUND)
    }
}
