package example

import arrow.AutoCloseImplementation
import arrow.continuations.SuspendApp
import arrow.fx.coroutines.ResourceScope
import arrow.fx.coroutines.resourceScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import uring.Server
import uring.UringConfig
import uring.http.HttpRequest
import uring.http.HttpResponse
import uring.http.serveHttp

/** The resources of an app, released in reverse order, and the servers that keep it running. */
@OptIn(AutoCloseImplementation::class)
class ServerAppScope internal constructor(
    resources: ResourceScope,
    internal val servers: CoroutineScope,
) : ResourceScope by resources

/**
 * The edge of a server: a thin wrapper over Arrow's [SuspendApp]. The app runs for as long as its servers do, also after
 * [block] has returned. It ends in one of three ways, and each releases the resources, the last one first:
 *
 * | | exit code |
 * |---|---|
 * | `SIGINT`, `SIGTERM` | 130, 143 |
 * | [block] or a server fails | 255 |
 * | every server was stopped by the app itself | 0 |
 *
 * [timeout] is for a signal: when the resources are not released by then, the process exits without them, with 143 on
 * the JVM and 255 on Native. It has to cover the timeout of [uringServer] and the release of all other resources, and to
 * stay below the time that the platform gives the process, 30 seconds on Kubernetes.
 */
fun serverApp(timeout: Duration = 25.seconds, block: suspend ServerAppScope.() -> Unit) =
    SuspendApp(timeout = timeout) {
        ignoreFurtherSignals()
        try {
            resourceScope {
                val resources = this
                // The servers are waited for inside of the resources: these are released once the wait is over.
                coroutineScope { ServerAppScope(resources, this).block() }
            }
        } catch (signalled: CancellationException) {
            // What a release fails with is only added to the cancellation, which nobody prints.
            signalled.suppressedExceptions.forEach { it.printStackTrace() }
            throw signalled
        }
    }

/**
 * The first `SIGINT` or `SIGTERM` stops the app, and the ones after it do nothing. On Native the handler of SuspendApp
 * never returns, so each further signal would hold one more thread. Once that is the thread of the garbage collector, a
 * shutdown that needs a collection hangs.
 */
internal expect fun ignoreFurtherSignals()

/**
 * An HTTP server as a resource: its release is [Server.stop]. What it uses has to be installed before it, and is released
 * after it. A server that fails ends the app, which would otherwise live on and serve nobody.
 */
suspend fun ServerAppScope.uringServer(
    config: UringConfig,
    gracePeriod: Duration = 5.seconds,
    timeout: Duration = gracePeriod + 5.seconds,
    handler: suspend (HttpRequest, HttpResponse) -> Unit,
): Server {
    // Acquiring a resource cannot be cancelled: after a signal the block would run on to here, and open the server.
    currentCoroutineContext().ensureActive()
    val server = install({
        Server(config) { connection -> connection.serveHttp { request, response -> handler(request, response) } }.start()
    }) { server, _ ->
        // The process is about to exit, so a handler that does not end is left behind.
        if (!server.stop(gracePeriod, timeout)) println("a handler still runs after $timeout: exiting without it")
    }
    servers.launch { server.join() }
    return server
}
