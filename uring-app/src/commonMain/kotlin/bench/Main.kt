package bench

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import uring.Server
import uring.TcpConnection
import uring.TlsConfig
import uring.UringConfig
import uring.http.HTTP_APPLICATION_PROTOCOLS
import uring.http.serveHttp

// The workload of shared/src/bench/Workload.kt on our own io_uring core: the same response bytes, from paths read
// where the kernel wrote them.

expect fun env(name: String): String?

private val PLAINTEXT = "/plaintext".encodeToByteArray()
private val USERS = "/users/".encodeToByteArray()
private val TEXT_PLAIN = "text/plain".encodeToByteArray()
private val JSON = "application/json".encodeToByteArray()
private val HELLO = "Hello, World!".encodeToByteArray()
private val EMPTY = ByteArray(0)

// Not benchmarked: they check that delay and withTimeout run on the ring's timers, and that a request body comes whole
// (scripts/edge.sh).
private val SLEEP = "/sleep".encodeToByteArray()
private val TIMEOUT = "/timeout".encodeToByteArray()
private val ECHO = "/echo".encodeToByteArray()
private val OCTETS = "application/octet-stream".encodeToByteArray()

private data class User(val id: Int, val name: String)

private fun lookup(id: Int): User? = if (id == 42) User(42, "Ada") else null

// With TLS_CERT and TLS_KEY, PEM files, a second server takes HTTPS on TLS_PORT, HTTP/2 or HTTP/1.1 by ALPN.
fun main(): Unit = runBlocking {
    val threads = env("THREADS")?.toInt() ?: 4
    val pin = env("PIN") == "1"
    val config = UringConfig(port = env("PORT")?.toInt() ?: 8080, threads = threads, pin = pin)
    val server = Server(config, ::serve).start()
    println("uring: $threads proactors on :${config.port}")
    val tlsServer = env("TLS_CERT")?.let { certificate ->
        val tls = TlsConfig(certificate, env("TLS_KEY") ?: error("TLS_KEY is not set"), HTTP_APPLICATION_PROTOCOLS)
        val tlsConfig = UringConfig(port = env("TLS_PORT")?.toInt() ?: 8443, threads = threads, pin = pin, tls = tls)
        Server(tlsConfig, ::serve).start().also { println("uring: $threads proactors on :${tlsConfig.port} with TLS") }
    }
    server.join()
    tlsServer?.join()
}

private suspend fun serve(connection: TcpConnection) {
    connection.serveHttp { request, response ->
        when {
            request.pathEquals(PLAINTEXT) -> response.respond(200, TEXT_PLAIN, HELLO)
            request.pathStartsWith(USERS) -> {
                val user = request.pathInt(USERS.size)?.let(::lookup)
                if (user == null) response.respond(404, null, EMPTY)
                else response.respond(200, JSON, "{\"id\":${user.id},\"name\":\"${user.name}\"}".encodeToByteArray())
            }
            request.pathEquals(SLEEP) -> {
                delay(20)
                response.respond(200, TEXT_PLAIN, "slept".encodeToByteArray())
            }
            request.pathEquals(TIMEOUT) -> try {
                withTimeout(10) { delay(1_000) }
                response.respond(200, TEXT_PLAIN, "no timeout".encodeToByteArray())
            } catch (_: TimeoutCancellationException) {
                response.respond(200, TEXT_PLAIN, "timed out".encodeToByteArray())
            }
            request.pathEquals(ECHO) -> response.respond(200, OCTETS, request.readBody())
            else -> response.respond(404, null, EMPTY)
        }
    }
}
