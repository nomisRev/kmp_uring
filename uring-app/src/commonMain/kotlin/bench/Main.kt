package bench

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import uring.Server
import uring.UringConfig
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

// Not benchmarked: they check that delay and withTimeout run on the ring's timers.
private val SLEEP = "/sleep".encodeToByteArray()
private val TIMEOUT = "/timeout".encodeToByteArray()

private data class User(val id: Int, val name: String)

private fun lookup(id: Int): User? = if (id == 42) User(42, "Ada") else null

fun main() {
    val threads = env("THREADS")?.toInt() ?: 4
    val config = UringConfig(
        port = env("PORT")?.toInt() ?: 8080,
        threads = threads,
        pin = env("PIN") == "1",
    )
    val server = Server(config) { connection ->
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
                else -> response.respond(404, null, EMPTY)
            }
        }
    }.start()
    println("uring: $threads proactors on :${config.port}")
    runBlocking { server.join() }
}
