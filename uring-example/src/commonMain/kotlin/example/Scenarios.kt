package example.scenarios

import example.background
import example.blockThread
import example.database
import example.env
import example.exitNow
import example.serverApp
import example.uringServer
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uring.Server
import uring.UringConfig
import uring.http.HttpRequest

private val TEXT = "text/plain".encodeToByteArray()
private val BIG = ByteArray(32 shl 20) { 'x'.code.toByte() }

private fun millis(name: String) = env(name)?.toInt()?.milliseconds

/** The app of scripts/check-example.sh: the resources of the example, and a path for each way a handler can behave. */
fun main() = serverApp(timeout = millis("APP_TIMEOUT") ?: 25.seconds) {
    millis("SLOW_START")?.let { slow ->
        install({ println("starting slowly"); delay(slow) }) { _, _ -> println("slow start released") }
    }
    val database = database()
    if (env("FAIL_START") == "1") error("cannot start")
    if (env("FAIL_RELEASE") == "1") install({ }) { _, _ -> error("cannot release") }
    val background = background()
    val quiet = CoroutineExceptionHandler { _, failure -> println("background failed: ${failure.message}") }
    val grace = millis("GRACE") ?: 5.seconds
    lateinit var server: Server
    val config = UringConfig(port = env("PORT")!!.toInt(), threads = env("THREADS")?.toInt() ?: 2)
    server = uringServer(config, grace, millis("TIMEOUT") ?: (grace + 5.seconds)) { request, response ->
        suspend fun ok(text: String) = response.respond(200, TEXT, text.encodeToByteArray())
        when {
            request.at("/users/") -> ok(database.find(request.number("/users/")) ?: "nobody")
            request.at("/slow/") -> try {
                println("handler entered")
                delay(request.number("/slow/").milliseconds)
                ok("slow ${database.find(42)}")
            } finally {
                println("handler left")
            }
            // Cancelled, it takes this long to clean up, and needs the database for it.
            request.at("/cleanup/") -> try {
                println("handler entered")
                awaitCancellation()
            } finally {
                println("handler cancelled")
                withContext(NonCancellable) {
                    delay(request.number("/cleanup/").milliseconds)
                    println("handler cleaned up with ${database.find(42)}")
                }
            }
            request.at("/stubborn/") -> {
                println("handler entered")
                withContext(NonCancellable) { delay(request.number("/stubborn/").milliseconds) }
            }
            request.at("/block/") -> {
                println("handler entered")
                blockThread(request.number("/block/"))
            }
            request.at("/background/") -> {
                val time = request.number("/background/").milliseconds
                background.launch(quiet) {
                    delay(time)
                    println("background work done with ${database.find(42)}")
                }
                ok("accepted")
            }
            request.at("/background-fails") -> {
                background.launch(quiet) { error("on purpose") }
                ok("accepted")
            }
            request.at("/big") -> {
                println("handler entered")
                response.respond(200, TEXT, BIG)
            }
            request.at("/throw") -> error("handler failed on purpose")
            request.at("/complete") -> {
                ok("bye")
                background.launch { server.stop() }
            }
            request.at("/exit/") -> exitNow(request.number("/exit/"))
            else -> response.respond(404, null, ByteArray(0))
        }
    }
    println("listening on ${server.port}")
    if (env("AWAIT") == "1") awaitCancellation()
}

private fun HttpRequest.at(path: String) = pathStartsWith(path.encodeToByteArray())

private fun HttpRequest.number(prefix: String) = pathInt(prefix.length) ?: error("no number")
