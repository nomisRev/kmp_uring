package example

import arrow.fx.coroutines.ResourceScope
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import uring.Server
import uring.UringConfig
import uring.http.HttpRequest
import uring.http.HttpResponse
import uring.http.serveHttp

expect fun env(name: String): String?

/** Stands in for a connection pool. */
class Database {
    @Volatile
    private var open = true

    suspend fun find(id: Int): String? {
        delay(1.milliseconds)
        check(open) { "the database is closed" }
        return if (id == 42) "Ada" else null
    }

    fun close() {
        open = false
        println("database closed")
    }
}

suspend fun ResourceScope.database(): Database =
    install({ Database().also { println("database open") } }) { database, _ -> database.close() }

/**
 * An HTTP server as a resource: its release is [Server.stop]. What it uses has to be installed before it, and is released
 * after it. Wait in [Server.join], which throws when a ring fails: the app would otherwise live on and serve nobody.
 */
suspend fun ResourceScope.uringServer(
    config: UringConfig,
    gracePeriod: Duration = 5.seconds,
    timeout: Duration = gracePeriod + 5.seconds,
    handler: suspend (HttpRequest, HttpResponse) -> Unit,
): Server {
    currentCoroutineContext().ensureActive()
    return install({
        Server(config) { connection -> connection.serveHttp { request, response -> handler(request, response) } }.start()
    }) { server, _ ->
        // The process is about to exit, so a handler that does not end is left behind.
        if (!server.stop(gracePeriod, timeout)) println("a handler still runs after $timeout: exiting without it")
    }
}
