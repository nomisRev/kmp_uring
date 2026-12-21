package uring.http

import java.net.ConnectException
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import uring.Server
import uring.TcpConnection
import uring.UringConfig

private const val PORT = 18182
private const val GET = "GET / HTTP/1.1\r\nHost: a\r\n\r\n"
private const val KEPT = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
private const val LAST = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 2\r\n\r\nok"
private val OK = "ok".encodeToByteArray()

// How HTTP connections end when the server stops (RFC 9112, 9.6). Run by scripts/check-uring.sh.
fun main() {
    // A handler at work when the server stops: its response is the last, and the request behind it is not taken.
    stopping(GET + GET, LAST) { _, response, entered, go ->
        entered.countDown()
        go.await()
        response.respond(200, null, OK)
    }
    // The response was written before the server stopped and kept the connection: the request behind it is answered.
    stopping(GET + GET + GET, KEPT + LAST) { _, response, entered, go ->
        response.respond(200, null, OK)
        entered.countDown()
        go.await()
    }

    val server = Server(UringConfig(port = PORT)) { it.serveHttp { _, response -> response.respond(200, null, OK) } }.start()
    connect().use { idle ->
        idle.send(GET)
        check(String(idle.getInputStream().readNBytes(KEPT.length)) == KEPT)
        connect().use {
            it.send("GET / HTTP/1.1\r\nHost: a\r\nConnection: close\r\n\r\n")
            check(it.rest() == LAST)
        }
        runBlocking { check(server.stop(5.seconds, 5.seconds)) }
        check(idle.rest() == "")
    }
    println("HTTP checks passed")
}

private fun stopping(
    requests: String,
    expected: String,
    handler: suspend (HttpRequest, HttpResponse, CountDownLatch, CompletableDeferred<Unit>) -> Unit,
) {
    val entered = CountDownLatch(1)
    val go = CompletableDeferred<Unit>()
    val closing = CompletableDeferred<TcpConnection>()
    val stopped = AtomicInteger()
    val server = Server(UringConfig(port = PORT)) { c ->
        closing.complete(c)
        c.serveHttp { request, response -> handler(request, response, entered, go) }
    }.start()
    connect().use { socket ->
        socket.send(requests)
        check(entered.await(5, TimeUnit.SECONDS))
        val stop = thread { runBlocking { if (server.stop(5.seconds)) stopped.incrementAndGet() } }
        val connection = runBlocking { closing.await() }
        while (!connection.isClosing) Thread.sleep(1)
        check(stopped.get() == 0)
        go.complete(Unit)
        val answer = socket.rest()
        check(answer == expected) { answer }
        stop.join()
        check(stopped.get() == 1)
    }
}

private fun connect(): Socket {
    repeat(300) {
        try {
            return Socket("127.0.0.1", PORT).apply { soTimeout = 5000 }
        } catch (_: ConnectException) {
            Thread.sleep(10)
        }
    }
    error("Listener did not start")
}

private fun Socket.send(text: String) = getOutputStream().write(text.encodeToByteArray())
private fun Socket.rest(): String = String(getInputStream().readAllBytes())
