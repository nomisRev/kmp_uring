package uring.http

import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import uring.Server
import uring.TcpConnection
import uring.UringConfig

private const val PORT = 18182
private const val GET = "GET / HTTP/1.1\r\nHost: a\r\n\r\n"
private const val KEPT = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
private const val LAST = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 2\r\n\r\nok"
private val OK = "ok".encodeToByteArray()
private val X = "x".encodeToByteArray()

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

    val server = Server(UringConfig(port = PORT)) { it.serveHttp { _, response -> response.respond(200, null, OK) } }.started()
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
    splitHeads()
    connectionField()
    lastResponseIsWhole()
    println("HTTP checks passed")
}

// Heads split across receives, wherever the split falls, and however much comes behind them.
private fun splitHeads() {
    for (size in listOf(64, 128, 8192)) {
        val server = Server(UringConfig(port = 0, recvBufferSize = size, recvBuffers = 16)) {
            it.serveHttp { request, response -> response.respond(200, null, request.header(X)!!.encodeToByteArray()) }
        }.started()
        for (count in listOf(1, 500, 5000)) Socket("127.0.0.1", server.port).use { socket ->
            socket.soTimeout = 5000
            val writer = thread {
                socket.send((1..count).joinToString("") { "GET / HTTP/1.1\r\nX: $it\r\n\r\n" })
                socket.shutdownOutput()
            }
            val answer = socket.rest()
            writer.join()
            val expected = (1..count).joinToString("") { "HTTP/1.1 200 OK\r\nContent-Length: ${"$it".length}\r\n\r\n$it" }
            check(answer == expected) { "$count requests, buffers of $size: ${answer.takeLast(200)}" }
        }
        // The limit of a head holds whether or not it is split.
        for ((length, status) in listOf(8191 to "200", 8192 to "200", 8193 to "431", 20_000 to "431")) {
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = 5000
                val before = "GET / HTTP/1.1\r\nConnection: close\r\nX: 1\r\nY: "
                socket.send(before + "y".repeat(length - before.length - 4) + "\r\n\r\n" + GET)
                val answer = socket.rest()
                check(answer.startsWith("HTTP/1.1 $status ")) { "a head of $length, buffers of $size: $answer" }
            }
        }
        runBlocking { check(server.stop(5.seconds, 10.seconds)) }
    }
}

// Field lines of one name are one list (RFC 9110, 5.3), and `close` in it wins (RFC 9112, 9.3).
private fun connectionField() {
    val server = Server(UringConfig(port = 0)) { it.serveHttp { _, response -> response.respond(200, null, OK) } }.started()
    for (lines in listOf("Connection: close\r\nConnection: keep-alive", "Connection: keep-alive\r\nConnection: close", "Connection: close, keep-alive")) {
        for (version in 0..1) Socket("127.0.0.1", server.port).use {
            it.soTimeout = 5000
            it.send("GET / HTTP/1.$version\r\nHost: a\r\n$lines\r\n\r\n")
            val answer = it.rest()
            check(answer == LAST) { "$lines: $answer" }
        }
    }
    runBlocking { check(server.stop(5.seconds, 10.seconds)) }
}

// A client that goes on sending still gets all of the last response: of a request that says close, and of a stopping server.
private fun lastResponseIsWhole() {
    val body = ByteArray(8 shl 20) { 'x'.code.toByte() }
    for (stops in listOf(false, true)) repeat(5) {
        val entered = CountDownLatch(1)
        val connection = CompletableDeferred<TcpConnection>()
        val server = Server(UringConfig(port = 0)) {
            connection.complete(it)
            it.serveHttp { _, response ->
                entered.countDown()
                while (stops && !it.isClosing) delay(1)
                response.respond(200, null, body)
            }
        }.started()
        Socket().use { socket ->
            socket.receiveBufferSize = 65536
            socket.soTimeout = 5000
            socket.connect(InetSocketAddress("127.0.0.1", server.port))
            socket.send("GET / HTTP/1.1\r\nHost: a\r\n${if (stops) "" else "Connection: close\r\n"}\r\n")
            check(entered.await(5, TimeUnit.SECONDS))
            val done = AtomicBoolean()
            val talker = thread {
                while (!done.get()) {
                    if (runCatching { socket.send(GET) }.isFailure) break
                    Thread.sleep(1)
                }
            }
            val stop = if (stops) thread { runBlocking { check(server.stop(5.seconds, 10.seconds)) } } else null
            var total = 0L
            val buffer = ByteArray(65536)
            while (true) {
                val n = socket.getInputStream().read(buffer)
                if (n < 0) break
                total += n
                if (total % (1 shl 20) < n) Thread.sleep(5) // slower than the server
            }
            check(total > body.size) { "stops $stops: $total" }
            done.set(true)
            talker.join()
            socket.close()
            stop?.join()
        }
        runBlocking { check(server.stop(5.seconds, 10.seconds)) }
    }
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
    }.started()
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
        socket.close()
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

private fun Server.started() = runBlocking { start() }
