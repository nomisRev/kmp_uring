package bench

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.IO
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import uring.Server
import uring.TcpConnection
import uring.TlsConfig
import uring.UringConfig
import uring.http.HTTP_APPLICATION_PROTOCOLS
import uring.http.HttpFields
import uring.http.HttpTimeouts
import uring.http.serveHttp

// The workload of shared/src/bench/Workload.kt on our own io_uring core: the same response bytes, from paths read
// where the kernel wrote them.

expect fun env(name: String): String?

// Blocks until the process gets SIGTERM or SIGINT.
expect fun awaitTermination()

private val PLAINTEXT = "/plaintext".encodeToByteArray()
private val USERS = "/users/".encodeToByteArray()
private val TEXT_PLAIN = "text/plain".encodeToByteArray()
private val JSON = "application/json".encodeToByteArray()
private val HELLO = "Hello, World!".encodeToByteArray()
private val EMPTY = ByteArray(0)

// Not benchmarked: they check that delay and withTimeout run on the ring's timers, that a request body comes whole
// (scripts/edge.sh), and what proxies and clients do with streamed responses, trailers and a stop (scripts/interop.sh).
private val SLEEP = "/sleep".encodeToByteArray()
private val TIMEOUT = "/timeout".encodeToByteArray()
private val ECHO = "/echo".encodeToByteArray()
private val OCTETS = "application/octet-stream".encodeToByteArray()
private val SLOW = "/slow".encodeToByteArray()
private val STREAM = "/stream".encodeToByteArray()
private val PART = "part\n".encodeToByteArray()
private val PARTS = HttpFields().add("x-parts".encodeToByteArray(), "3".encodeToByteArray())
private val LARGE = "/large".encodeToByteArray()

// Lines 00000000 to 00524287, 4.5 MiB: what `seq -f %08.0f 0 524287` prints.
private const val LINES = 1 shl 19
private const val LINE = 9
private const val LINES_A_WRITE = 4096

private data class User(val id: Int, val name: String)

private fun lookup(id: Int): User? = if (id == 42) User(42, "Ada") else null

private var timeouts = HttpTimeouts.DEFAULT

// With TLS_CERT and TLS_KEY, PEM files, a second server takes HTTPS on TLS_PORT, HTTP/2 or HTTP/1.1 by ALPN. A
// connection may be idle for IDLE_SECONDS, 60 by default. SIGTERM or SIGINT stops both, and gives the requests in
// flight 5 s.
@OptIn(DelicateCoroutinesApi::class)
fun main(): Unit = runBlocking {
    val threads = env("THREADS")?.toInt() ?: 4
    val pin = env("PIN") == "1"
    env("IDLE_SECONDS")?.let { timeouts = HttpTimeouts(idle = it.toInt().seconds) }
    val config = UringConfig(port = env("PORT")?.toInt() ?: 8080, threads = threads, pin = pin)
    val server = Server(config, ::serve).start()
    println("uring: $threads proactors on :${config.port}")
    val tlsServer = env("TLS_CERT")?.let { certificate ->
        val tls = TlsConfig(certificate, env("TLS_KEY") ?: error("TLS_KEY is not set"), HTTP_APPLICATION_PROTOCOLS)
        val tlsConfig = UringConfig(port = env("TLS_PORT")?.toInt() ?: 8443, threads = threads, pin = pin, tls = tls)
        Server(tlsConfig, ::serve).start().also { println("uring: $threads proactors on :${tlsConfig.port} with TLS") }
    }
    val servers = listOfNotNull(server, tlsServer)
    // Not a child: a failed server ends main, while this thread still waits for a signal.
    GlobalScope.launch(Dispatchers.IO) {
        awaitTermination()
        println("uring: stopping")
        for (s in servers) launch { s.stop(5.seconds) }
    }
    for (s in servers) s.join()
    println("uring: stopped")
}

private suspend fun serve(connection: TcpConnection) {
    connection.serveHttp(timeouts) { request, response ->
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
            request.pathEquals(SLOW) -> {
                delay(2_000)
                response.respond(200, TEXT_PLAIN, "slow".encodeToByteArray())
            }
            // Three parts 10 ms apart, each sent as it is written, then the trailers.
            request.pathEquals(STREAM) -> response.stream(200, TEXT_PLAIN) { body ->
                repeat(3) {
                    body.write(PART)
                    body.flush()
                    delay(10)
                }
                body.trailers(PARTS)
            }
            request.pathEquals(LARGE) -> response.stream(200, TEXT_PLAIN, contentLength = LINES.toLong() * LINE) { body ->
                val lines = ByteArray(LINES_A_WRITE * LINE)
                for (first in 0 until LINES step LINES_A_WRITE) {
                    for (i in 0 until LINES_A_WRITE) {
                        var n = first + i
                        for (d in 7 downTo 0) {
                            lines[i * LINE + d] = ('0'.code + n % 10).toByte()
                            n /= 10
                        }
                        lines[i * LINE + 8] = '\n'.code.toByte()
                    }
                    body.write(lines)
                }
            }
            else -> response.respond(404, null, EMPTY)
        }
    }
}
