package uring.http

import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpClient.Version.HTTP_1_1
import java.net.http.HttpClient.Version.HTTP_2
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.time.Duration
import java.util.Arrays
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import uring.Server
import uring.TcpConnection
import uring.TlsConfig
import uring.UringConfig
import uring.copyFromNative
import java.net.http.HttpRequest as ClientRequest

private const val SECURE = 18186
private const val CLEAR = 18187

// Each body: past 2^32 bytes, so that each count of a stream's or a connection's bytes passes 32 bits. LONG_GIB makes
// it another number of GiB, and 0 leaves the bodies out.
private val SIZE = (System.getenv("LONG_GIB")?.toLong() ?: 5) shl 30
private val TAKE = "/take".encodeToByteArray()
private val GIVE = "/give".encodeToByteArray()
private val GIVE_LENGTH = "/give-length".encodeToByteArray()
private val HOP = "/hop".encodeToByteArray()
private val HELLO = "Hello, World!".encodeToByteArray()

// Byte k of a body is k % 251, so that a part out of its place does not match. Written again and again from its start,
// PIECE bytes at a time, a multiple of 251, it goes on.
private val PATTERN = ByteArray(251 * 1024) { (it % 251).toByte() }
private const val PIECE = 251 * 256

// Connections that live long, and load from other threads, with the JDK's client. One connection each over HTTP/2 and
// HTTP/1.1 with TLS, and over HTTP/1.1 without, takes two bodies of 5 GiB and gives two, with a length and without,
// every byte checked. A million requests on one HTTP/2 connection turn its HPACK table over (Http2Checks). Then
// handlers that leave the ring for another dispatcher and come back, from many connections at once, while the
// certificate is loaded again and again and new connections shake hands, and a stop amid them. Run by
// scripts/check-uring.sh.
fun main() {
    val dir = Files.createTempDirectory("long").toFile()
    val trust = certificate(dir)
    val accepted = AtomicInteger()
    val handler: suspend (TcpConnection) -> Unit = {
        accepted.incrementAndGet()
        it.serveHttp(maxRequestBody = Long.MAX_VALUE) { request, response -> serve(request, response) }
    }
    val tls = TlsConfig("$dir/chain.pem", "$dir/key.pem", HTTP_APPLICATION_PROTOCOLS)
    val secure = Server(UringConfig(port = SECURE, threads = 2, tls = tls), handler).started()
    val clear = Server(UringConfig(port = CLEAR, threads = 2), handler).started()
    val clients = listOf(
        Triple("HTTP/2 over TLS", client(trust, HTTP_2), "https://localhost:$SECURE"),
        Triple("HTTP/1.1 over TLS", client(trust, HTTP_1_1), "https://localhost:$SECURE"),
        Triple("HTTP/1.1", HttpClient.newBuilder().version(HTTP_1_1).build(), "http://127.0.0.1:$CLEAR"),
    )
    for ((name, client, base) in clients.takeIf { SIZE > 0 }.orEmpty()) {
        val before = accepted.get()
        val took = measureTime { client.use { longBodies(name, it, base) } }
        check(accepted.get() == before + 1) { "$name: ${accepted.get() - before} connections" }
        println("$name: ${4 * SIZE shr 30} GiB on one connection in $took")
    }
    val requests = System.getenv("CHURN_REQUESTS")?.toInt() ?: 1_000_000
    println("$requests requests turned an HPACK table over in ${measureTime { hpackChurn(requests) }}")
    hopsUnderLoad(secure, trust)
    stopUnderLoad(secure, trust)
    check(runBlocking { clear.stop(5.seconds) })
    println("long checks passed")
}

private suspend fun serve(request: HttpRequest, response: HttpResponse) {
    when {
        request.pathEquals(TAKE) -> {
            var length = 0L
            var wrong = -1L
            var part = ByteArray(65536)
            while (request.receiveBody()) {
                val n = request.bodyLength
                if (part.size < n) part = ByteArray(n)
                copyFromNative(request.bodyAddress, part, 0, n)
                if (wrong < 0 && !follows(part, n, length)) wrong = length
                length += n
            }
            response.respond(200, null, "$length $wrong".encodeToByteArray())
        }
        request.pathEquals(GIVE) || request.pathEquals(GIVE_LENGTH) -> {
            val length = if (request.pathEquals(GIVE_LENGTH)) SIZE else -1
            response.stream(200, null, contentLength = length) { body ->
                var sent = 0L
                while (sent < SIZE) {
                    val n = minOf(PIECE.toLong(), SIZE - sent).toInt()
                    body.write(PATTERN, 0, n)
                    sent += n
                }
            }
        }
        request.pathEquals(HOP) -> {
            withContext(Dispatchers.Default) {}
            response.respond(200, null, HELLO)
        }
        else -> response.respond(404, null, ByteArray(0))
    }
}

// Whether the [n] bytes of [part] are those at [offset] of a body.
private fun follows(part: ByteArray, n: Int, offset: Long): Boolean {
    var i = 0
    while (i < n) {
        val at = ((offset + i) % 251).toInt()
        val m = minOf(n - i, PATTERN.size - at)
        if (Arrays.mismatch(part, i, i + m, PATTERN, at, at + m) >= 0) return false
        i += m
    }
    return true
}

// A body of [size] bytes.
private class PatternStream(private val size: Long) : InputStream() {
    private var at = 0L

    override fun read(): Int = if (at >= size) -1 else PATTERN[(at++ % 251).toInt()].toInt() and 0xFF

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (at >= size) return -1
        val n = minOf(len.toLong(), size - at, PIECE.toLong()).toInt()
        System.arraycopy(PATTERN, (at % 251).toInt(), b, off, n)
        at += n
        return n
    }
}

// Two bodies up, with a length and without, and two down, on the one connection of [client].
private fun longBodies(name: String, client: HttpClient, base: String) {
    val version = if (name.startsWith("HTTP/2")) HTTP_2 else HTTP_1_1
    for (length in listOf(SIZE, -1L)) {
        val stream = BodyPublishers.ofInputStream { PatternStream(SIZE) }
        val body = if (length < 0) stream else BodyPublishers.fromPublisher(stream, length)
        val request = ClientRequest.newBuilder(URI("$base/take")).timeout(Duration.ofMinutes(5)).POST(body).build()
        val response = client.send(request, BodyHandlers.ofString())
        check(response.version() == version && response.statusCode() == 200 && response.body() == "$SIZE -1") {
            "$name, up with length $length: ${response.version()} ${response.statusCode()} ${response.body()}"
        }
    }
    for (path in listOf("/give", "/give-length")) {
        val request = ClientRequest.newBuilder(URI("$base$path")).timeout(Duration.ofMinutes(5)).build()
        val response = client.send(request, BodyHandlers.ofInputStream())
        check(response.version() == version && response.statusCode() == 200) { "$name, $path: ${response.statusCode()}" }
        if (path == "/give-length") {
            val length = response.headers().firstValueAsLong("content-length").orElse(-1)
            check(length == SIZE) { "$name, $path: Content-Length $length" }
        }
        var received = 0L
        val buffer = ByteArray(1 shl 20)
        response.body().use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                check(follows(buffer, n, received)) { "$name, $path: wrong bytes at $received" }
                received += n
            }
        }
        check(received == SIZE) { "$name, $path: $received bytes" }
    }
}

private fun hop() = ClientRequest.newBuilder(URI("https://localhost:$SECURE/hop")).timeout(Duration.ofSeconds(10)).build()

// Requests whose handlers go to Dispatchers.Default and back, from many connections at once, for 10 s: over HTTP/2,
// over HTTP/1.1, and on a new connection each. Meanwhile the certificate is loaded again every 10 ms, so that
// handshakes take a context that a reload may be replacing.
private fun hopsUnderLoad(server: Server, trust: SSLContext) {
    val failures = ConcurrentLinkedQueue<String>()
    val answered = AtomicLong()
    val handshakes = AtomicLong()
    val end = System.nanoTime() + 10_000_000_000
    fun answer(version: HttpClient.Version, status: Int?, body: String?, error: Throwable?): Boolean {
        if (error == null && status == 200 && body == "Hello, World!") return true
        failures.add("$version: ${error ?: "$status $body"}")
        return false
    }
    val kept = listOf(HTTP_2, HTTP_2, HTTP_1_1, HTTP_1_1).map { version ->
        thread {
            client(trust, version).use { c ->
                // One request first: the JDK's HTTP/2 client given 100 before it has a connection opens one for each,
                // past the 400 file descriptors of check-uring.sh.
                val first = runCatching { c.send(hop(), BodyHandlers.ofString()) }
                if (answer(version, first.getOrNull()?.statusCode(), first.getOrNull()?.body(), first.exceptionOrNull())) {
                    answered.incrementAndGet()
                }
                val inFlight = if (version == HTTP_2) 100 else 16
                val slots = Semaphore(inFlight)
                while (System.nanoTime() < end) {
                    slots.acquire()
                    c.sendAsync(hop(), BodyHandlers.ofString()).whenComplete { r, e ->
                        if (answer(version, r?.statusCode(), r?.body(), e)) answered.incrementAndGet()
                        slots.release()
                    }
                }
                slots.acquire(inFlight)
            }
        }
    }
    val fresh = List(2) {
        thread {
            while (System.nanoTime() < end) {
                client(trust, HTTP_2).use { c ->
                    val r = runCatching { c.send(hop(), BodyHandlers.ofString()) }
                    if (answer(HTTP_2, r.getOrNull()?.statusCode(), r.getOrNull()?.body(), r.exceptionOrNull())) {
                        handshakes.incrementAndGet()
                    }
                }
            }
        }
    }
    var reloads = 0
    while (System.nanoTime() < end) {
        runBlocking { server.reloadCertificate() }
        reloads++
        Thread.sleep(10)
    }
    (kept + fresh).forEach { it.join() }
    check(failures.isEmpty()) { "${failures.size} failed, as ${failures.take(3)}" }
    println("${answered.get()} requests left the ring and came back, ${handshakes.get()} on connections of their own, " +
        "with $reloads reloads")
}

// A stop amid requests from many connections: each is answered, or its connection ends or is refused before its
// answer. None waits for an answer that does not come, and the stop takes less than its grace period. JDK 22's
// HTTP/2 client does not let the streams a GOAWAY keeps finish (HttpsChecks), so it sends over HTTP/1.1 alone.
private fun stopUnderLoad(server: Server, trust: SSLContext) {
    val versions = if (Runtime.version().feature() >= 24) listOf(HTTP_2, HTTP_1_1) else listOf(HTTP_1_1)
    val outcomes = ConcurrentHashMap<String, AtomicLong>()
    val wrong = ConcurrentLinkedQueue<String>()
    val running = AtomicBoolean(true)
    val clients = versions.map { version ->
        thread {
            client(trust, version).use { c ->
                val slots = Semaphore(32)
                while (running.get()) {
                    slots.acquire()
                    c.sendAsync(hop(), BodyHandlers.ofString()).whenComplete { r, e ->
                        val cause = if (e is CompletionException) e.cause else e
                        val outcome = when {
                            cause == null && r.statusCode() == 200 && r.body() == "Hello, World!" -> "answered"
                            cause == null -> "wrong".also { wrong.add("$version: ${r.statusCode()} ${r.body()}") }
                            cause is HttpTimeoutException -> "timed out".also { wrong.add("$version: $cause") }
                            else -> "ended"
                        }
                        outcomes.computeIfAbsent(outcome) { AtomicLong() }.incrementAndGet()
                        slots.release()
                    }
                }
                slots.acquire(32)
            }
        }
    }
    Thread.sleep(1000)
    var stopped = false
    val took = measureTime { stopped = runBlocking { server.stop(3.seconds) } }
    running.set(false)
    clients.forEach { it.join() }
    check(stopped && took < 3.seconds) { "stopped $stopped after $took" }
    check(wrong.isEmpty()) { "${wrong.size} wrong, as ${wrong.take(3)}" }
    println("stopped amid requests in $took: ${outcomes.entries.sortedBy { it.key }.joinToString { "${it.value} ${it.key}" }}")
}

private fun Server.started(): Server = also { runBlocking { start() } }
