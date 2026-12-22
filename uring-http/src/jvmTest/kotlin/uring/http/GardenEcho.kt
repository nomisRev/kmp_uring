package uring.http

import java.util.Base64
import kotlinx.coroutines.runBlocking
import uring.Server
import uring.UringConfig
import uring.copyFromNative

private val JSON = "application/json".encodeToByteArray()

/**
 * An origin for [HTTP Garden](https://github.com/narfindustries/http-garden), which sends the same bytes to many servers
 * and compares what each one parsed: every request it accepts is answered with 200 and its method, target, version,
 * fields and body as the Garden's JSON, each value in base64. Run by scripts/garden.sh, on PORT (8080).
 */
fun main() {
    val port = System.getenv("PORT")?.toInt() ?: 8080
    val server = Server(UringConfig(port = port, threads = 1)) { connection ->
        connection.serveHttp { request, response ->
            response.respond(200, JSON, "${echo(request)},\"body\":${base64(request.readBody())}}".encodeToByteArray())
        }
    }
    runBlocking {
        server.start()
        server.join()
    }
}

private fun base64(bytes: ByteArray) = "\"" + Base64.getEncoder().encodeToString(bytes) + "\""

// The Garden's JSON without its body and closing brace.
private fun echo(r: HttpRequest): String {
    fun bytes(start: Int, length: Int) = ByteArray(length).also { copyFromNative(r.base + start, it, 0, length) }
    val headers = (0 until r.headerCount).joinToString(",") { i ->
        "[" + base64(bytes(r.headerNameStart(i), r.headerNameLength(i))) + "," +
            base64(bytes(r.headerValueStart(i), r.headerValueLength(i))) + "]"
    }
    return "{\"method\":${base64(bytes(r.methodStart, r.methodLength))}," +
        "\"uri\":${base64(bytes(r.targetStart, r.targetLength))}," +
        "\"version\":${base64(bytes(r.targetStart + r.targetLength + 1, "HTTP/1.1".length))}," +
        "\"headers\":[$headers]"
}
