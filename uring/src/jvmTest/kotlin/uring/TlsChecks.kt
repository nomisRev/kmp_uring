package uring

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

private const val PORT = 18184
private val PROTOCOLS = listOf("h2", "http/1.1")

// TLS on the core, with the JDK's TLS as the client and the system's OpenSSL in the server. What curl and h2spec do not
// reach: records split anywhere, close_notify, key updates, failures that are not reported, a stop during a handshake,
// and what start says about a configuration that does not load. Run by scripts/check-uring.sh.
fun main() {
    val dir = Files.createTempDirectory("tls").toFile()
    val certificate = TestCertificate(dir, "server")
    startFailures(dir, certificate)
    val err = System.err
    val reports = ByteArrayOutputStream()
    System.setErr(PrintStream(reports, true))
    val server = runBlocking { Server(UringConfig(port = PORT, threads = 1, tls = certificate.config(PROTOCOLS)), ::echo).start() }
    try {
        alpn(certificate)
        keyExchange(certificate)
        largeEcho(certificate)
        recordsSplitAnywhere(certificate)
        closeNotify(certificate)
        keyUpdates(certificate)
        readOutputIsSent(certificate)
        alertForABadRecord(certificate)
        manyAtOnce(certificate)
        notTls(certificate)
        handshakeTimeout(certificate)
        withoutTimers(certificate)
        reload(dir, certificate)
        stopDuringHandshake(server)
    } finally {
        System.setErr(err)
    }
    check(reports.size() == 0) { "reported: $reports" }
    otherLibrary(certificate)
    dir.deleteRecursively()
    println("TLS checks passed")
}

// The protocol ALPN agreed on, then the input back, a chunk at a time. "bye" ends the handler.
private suspend fun echo(c: TcpConnection) {
    check(c.isTls)
    c.write("${c.applicationProtocol}\n".encodeToByteArray())
    c.flush()
    while (c.receive()) {
        val bytes = ByteArray(c.chunkLength).also { copyFromNative(c.chunkAddress, it, 0, it.size) }
        c.release()
        if (bytes.decodeToString() == "bye") return
        c.write(bytes)
        if (!c.hasMoreInput) c.flush()
    }
}

// Nothing listens after a start that throws: the configuration is loaded before the port.
private fun startFailures(dir: File, certificate: TestCertificate) {
    fun failure(tls: TlsConfig): String {
        val failure = runCatching { runBlocking { Server(UringConfig(port = PORT, tls = tls)) {}.start() } }.exceptionOrNull()
        check(failure is UringException) { "start did not fail: $failure" }
        ServerSocket(PORT).close()
        return failure.message!!
    }
    // First: once a library is loaded, the process keeps it.
    check(failure(certificate.config(library = "libssl-missing.so.3")).startsWith("cannot load libssl-missing.so.3"))
    check(failure(TlsConfig("${dir}/missing.pem", certificate.key)).startsWith("certificate chain ${dir}/missing.pem"))
    val other = TestCertificate(dir, "other")
    val mismatch = failure(TlsConfig(certificate.chain, other.key))
    check(mismatch.startsWith("private key ${other.key}") && "mismatch" in mismatch) { mismatch }
}

private fun alpn(certificate: TestCertificate) {
    for ((offered, agreed) in listOf(listOf("http/1.1") to "http/1.1", listOf("h2", "http/1.1") to "h2", null to "null")) {
        certificate.connect(PORT, offered).use { check(it.line() == agreed) { "$offered: ${it.line()}" } }
    }
    // A client that offers only protocols the server does not speak is refused (RFC 7301, 3.2).
    val refused = runCatching { certificate.connect(PORT, listOf("spdy/3")).use { it.line() } }.exceptionOrNull()
    check(refused is SSLException && refused.message!!.contains("no_application_protocol")) { "$refused" }
}

// Keys are exchanged over X25519, P-256 and P-384 only: on TLS 1.3, a client that offers only a finite field, the cost
// of whose arithmetic it chooses, or another curve, is refused. On TLS 1.2 the client has to offer the curve of the
// ECDSA certificate as well, P-256 here.
private fun keyExchange(certificate: TestCertificate) {
    fun connects(protocol: String, group: String) = runCatching {
        certificate.connect(PORT, protocols = arrayOf(protocol), groups = arrayOf(group)).use { it.line() }
    }.onFailure { check(it is SSLException) { "$protocol $group: $it" } }.getOrNull() == "null"
    for (group in listOf("x25519", "secp256r1", "secp384r1")) check(connects("TLSv1.3", group)) { group }
    for (group in listOf("ffdhe2048", "ffdhe8192", "secp521r1", "x448")) check(!connects("TLSv1.3", group)) { group }
    check(connects("TLSv1.2", "secp256r1"))
}

// Many records to a read and records split across reads, both ways, while the server writes as much as it reads.
private fun largeEcho(certificate: TestCertificate) = certificate.connect(PORT).use { s ->
    check(s.line() == "null")
    val sent = Random(1).nextBytes(1 shl 20)
    val writer = thread {
        for (at in sent.indices step 16384) s.outputStream.write(sent, at, minOf(16384, sent.size - at))
    }
    val back = s.inputStream.readNBytes(sent.size)
    writer.join()
    check(back.contentEquals(sent))
}

// The handshake and the records after it arrive a few bytes at a time.
private fun recordsSplitAnywhere(certificate: TestCertificate) = Proxy(PORT, piece = 7).use { proxy ->
    certificate.connect(proxy.port).use { s ->
        check(s.line() == "null")
        for (text in listOf("hello", "x".repeat(20_000))) {
            s.outputStream.write(text.encodeToByteArray())
            check(s.inputStream.readNBytes(text.length).decodeToString() == text)
        }
    }
}

// A handler that returns ends the connection with close_notify: on TLS 1.2 the last record is an alert, as the proxy
// sees, and the JDK reads the end of the stream, which it does not without one.
private fun closeNotify(certificate: TestCertificate) {
    Proxy(PORT, piece = 1 shl 16).use { proxy ->
        certificate.connect(proxy.port, protocols = arrayOf("TLSv1.2")).use { s ->
            check(s.line() == "null")
            s.outputStream.write("bye".encodeToByteArray())
            check(s.inputStream.read() == -1)
        }
        val records = proxy.recordTypes()
        check(records.last() == 21 && records.contains(23)) { "records $records" }
    }
    certificate.connect(PORT).use { s ->
        check(s.line() == "null")
        s.outputStream.write("bye".encodeToByteArray())
        check(s.inputStream.read() == -1)
    }
}

// On TLS 1.3 a second handshake of the JDK is a key update, which asks for one back (RFC 8446, 4.6.3).
private fun keyUpdates(certificate: TestCertificate) = certificate.connect(PORT).use { s ->
    check(s.line() == "null" && s.session.protocol == "TLSv1.3")
    repeat(3) { i ->
        s.startHandshake()
        s.outputStream.write("update $i".encodeToByteArray())
        check(s.inputStream.readNBytes(8).decodeToString() == "update $i")
    }
}

// What OpenSSL writes on a read goes out though the handler only waits for input, as the proxy sees: here the warning
// alert that refuses a renegotiation on TLS 1.2, which the client waits for. (The answer to a TLS 1.3 key update may
// wait for the next write, RFC 8446 4.6.3, and OpenSSL's does: keyUpdates.) With input in the same read as the request,
// the handler's flush of the echo comes while the alert is sent, and goes after it. The JDK then ends the connection.
private fun readOutputIsSent(certificate: TestCertificate) {
    for (input in listOf(null, "with")) Proxy(PORT, piece = 1 shl 16, gather = input != null).use { proxy ->
        certificate.connect(proxy.port, protocols = arrayOf("TLSv1.2")).use { s ->
            check(s.line() == "null")
            val before = proxy.recordTypesSoFar().size
            s.startHandshake()
            if (input != null) s.outputStream.write(input.encodeToByteArray())
            val expected = if (input == null) listOf(21) else listOf(21, 23)
            val deadline = System.nanoTime() + 2_000_000_000L
            while (proxy.recordTypesSoFar().size < before + expected.size && System.nanoTime() < deadline) Thread.sleep(10)
            val answered = proxy.recordTypesSoFar().drop(before)
            check(answered == expected) { "records after the renegotiation, with $input: $answered" }
        }
    }
}

// A record that does not decrypt is answered with a fatal alert, which OpenSSL writes on the read that fails. The
// handler then fails with a TlsException, and the connection ends once the alert is out. TLS 1.2 shows the alert's
// type, as 1.3 does not.
private fun alertForABadRecord(certificate: TestCertificate) {
    Socket("127.0.0.1", PORT).use { raw ->
        raw.soTimeout = 5000
        val s = certificate.connect(PORT, protocols = arrayOf("TLSv1.2"), raw = raw)
        check(s.line() == "null")
        raw.getOutputStream().write(byteArrayOf(23, 3, 3, 0, 40) + ByteArray(40) { 7 })
        val answer = raw.getInputStream().readAllBytes()
        check(answer.isNotEmpty() && answer[0] == 21.toByte()) { "answered ${answer.take(5)} before the end" }
    }
    certificate.connect(PORT).use { check(it.line() == "null") }
}

private fun manyAtOnce(certificate: TestCertificate) {
    val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
    val clients = List(100) { i ->
        thread {
            try {
                certificate.connect(PORT).use { s ->
                    check(s.line() == "null")
                    s.outputStream.write("client $i".encodeToByteArray())
                    check(s.inputStream.readNBytes("client $i".length).decodeToString() == "client $i")
                }
            } catch (failure: Throwable) {
                failures.add(failure)
            }
        }
    }
    clients.forEach { it.join() }
    check(failures.isEmpty()) { "${failures.size} failed: ${failures.first()}" }
}

// A client that speaks HTTP to the TLS port is closed on, and not reported: that is the peer's mistake.
private fun notTls(certificate: TestCertificate) {
    Socket("127.0.0.1", PORT).use { s ->
        s.soTimeout = 5000
        s.getOutputStream().write("GET / HTTP/1.1\r\nHost: a\r\n\r\n".encodeToByteArray())
        val answer = s.getInputStream().readAllBytes()
        check(answer.isEmpty() || answer[0] == 21.toByte()) { "answered ${answer.size} bytes" }
    }
    certificate.connect(PORT).use { check(it.line() == "null") }
}

// A peer that sends nothing, or stops within its ClientHello, is closed on once the handshake has taken too long. One
// whose handshake ended is not, however long it then waits.
private fun handshakeTimeout(certificate: TestCertificate) {
    val tls = TlsConfig(certificate.chain, certificate.key, handshakeTimeout = 300.milliseconds)
    val server = runBlocking { Server(UringConfig(port = PORT + 2, threads = 1, tls = tls), ::echo).start() }
    for (sent in listOf(ByteArray(0), byteArrayOf(0x16, 0x03, 0x01, 0x02, 0x00, 0x01))) {
        Socket("127.0.0.1", PORT + 2).use { s ->
            s.soTimeout = 5000
            s.getOutputStream().write(sent)
            var end = 0
            val took = measureTime { end = s.getInputStream().read() }
            check(end == -1 && took > 200.milliseconds && took < 2.seconds) { "sent ${sent.size} bytes: $end after $took" }
        }
    }
    certificate.connect(PORT + 2).use { s ->
        check(s.line() == "null")
        Thread.sleep(600)
        s.outputStream.write("late".encodeToByteArray())
        check(s.inputStream.readNBytes(4).decodeToString() == "late")
    }
    check(runBlocking { server.stop(1.seconds) })
}

// The deadlines of handshakes and lingers take no timer: with all of the ring's taken, a handshake runs and still has
// its deadline, and a handler that ends after a wait still lingers and ends.
private fun withoutTimers(certificate: TestCertificate) {
    val filled = CountDownLatch(1)
    val timers = CompletableDeferred<Job>()
    val tls = TlsConfig(certificate.chain, certificate.key, handshakeTimeout = 300.milliseconds)
    val server = runBlocking {
        Server(UringConfig(port = PORT + 3, threads = 1, tls = tls)) { c ->
            if (!timers.isCompleted) {
                timers.complete(CoroutineScope(currentCoroutineContext()[ContinuationInterceptor]!!).launch {
                    repeat(Proactor.MAX_TIMERS) {
                        launch {
                            try {
                                delay(60_000)
                            } catch (_: IllegalStateException) { // the table is full
                            }
                        }
                    }
                    yield() // behind the children, which take the timers first
                    filled.countDown()
                })
            }
            echo(c)
        }.start()
    }
    certificate.connect(PORT + 3).use { check(it.line() == "null") }
    check(filled.await(5, TimeUnit.SECONDS))
    Socket("127.0.0.1", PORT + 3).use { s ->
        s.soTimeout = 5000
        var end = 0
        val took = measureTime { end = s.getInputStream().read() }
        check(end == -1 && took > 200.milliseconds && took < 2.seconds) { "a silent peer: $end after $took" }
    }
    certificate.connect(PORT + 3).use { s ->
        check(s.line() == "null")
        s.outputStream.write("bye".encodeToByteArray())
        check(s.inputStream.read() == -1)
    }
    runBlocking {
        timers.await().cancelAndJoin()
        check(server.stop(1.seconds))
    }
}

// A renewed certificate, loaded again from the same files: new handshakes are made with it, a connection made before
// goes on, and files that do not load leave the server with what it had. A handler can reload too. A connection that
// had sent nothing yet shakes hands with the new one.
private fun reload(dir: File, first: TestCertificate) {
    val second = TestCertificate(dir, "renewed")
    val chain = File(dir, "live-chain.pem")
    val key = File(dir, "live-key.pem")
    fun use(certificate: TestCertificate) {
        File(certificate.chain).copyTo(chain, overwrite = true)
        File(certificate.key).copyTo(key, overwrite = true)
    }
    use(first)
    lateinit var server: Server
    val reloaded = CompletableDeferred<Throwable?>()
    server = runBlocking {
        Server(UringConfig(port = PORT + 4, threads = 2, tls = TlsConfig(chain.path, key.path, PROTOCOLS))) { c ->
            if (c.applicationProtocol == "http/1.1") reloaded.complete(runCatching { server.reloadCertificate() }.exceptionOrNull())
            echo(c)
        }.start()
    }
    fun SSLSocket.echoes() {
        outputStream.write("ping".encodeToByteArray())
        check(inputStream.readNBytes(4).decodeToString() == "ping")
    }
    val silent = Socket("127.0.0.1", PORT + 4)
    first.connect(PORT + 4, PROTOCOLS).use { before ->
        check(before.line() == "h2")
        // Accepted before the reload.
        Thread.sleep(200)
        use(second)
        runBlocking { server.reloadCertificate() }
        second.connect(PORT + 4, PROTOCOLS, raw = silent).use { check(it.line() == "h2") }
        // Two rings: each makes its handshakes with the new certificate, and ALPN still chooses.
        repeat(4) { second.connect(PORT + 4, PROTOCOLS).use { check(it.line() == "h2") } }
        check(runCatching { first.connect(PORT + 4).use { it.line() } }.exceptionOrNull() is SSLException)
        before.echoes()
        // A key that is not the certificate's.
        File(first.key).copyTo(key, overwrite = true)
        val failure = runCatching { runBlocking { server.reloadCertificate() } }.exceptionOrNull()
        check(failure is UringException && "key values mismatch" in failure.message!!) { "$failure" }
        second.connect(PORT + 4, PROTOCOLS).use {
            check(it.line() == "h2")
            it.echoes()
        }
        before.echoes()
    }
    use(first)
    second.connect(PORT + 4, listOf("http/1.1")).use { check(it.line() == "http/1.1") }
    check(runBlocking { withTimeout(5.seconds) { reloaded.await() } } == null)
    repeat(4) { first.connect(PORT + 4, PROTOCOLS).use { check(it.line() == "h2") } }
    check(runBlocking { server.stop(1.seconds) })
}

// A handshake that waits for the rest of the ClientHello does not hold up a stop.
private fun stopDuringHandshake(server: Server) = Socket("127.0.0.1", PORT).use { s ->
    s.getOutputStream().write(byteArrayOf(0x16, 0x03, 0x01, 0x02, 0x00, 0x01))
    Thread.sleep(100)
    var stopped = false
    val took = measureTime { stopped = runBlocking { server.stop(5.seconds) } }
    check(stopped && took < 1.seconds) { "stopped $stopped after $took" }
}

private fun otherLibrary(certificate: TestCertificate) {
    val failure = runCatching { runBlocking { Server(UringConfig(port = PORT, tls = certificate.config(library = "libssl.so"))) {}.start() } }
        .exceptionOrNull()
    check(failure is UringException && failure.message == "TLS uses libssl.so.3 in this process, so it cannot use libssl.so") { "$failure" }
}

private fun SSLSocket.line(): String {
    val line = ByteArrayOutputStream()
    while (true) {
        val b = inputStream.read()
        check(b >= 0) { "the connection ended" }
        if (b == '\n'.code) return line.toString()
        line.write(b)
    }
}

/** An ECDSA P-256 certificate for localhost from keytool, as PEM files, and a client context that trusts it. */
internal class TestCertificate(dir: File, name: String) {
    val chain = "$dir/$name-chain.pem"
    val key = "$dir/$name-key.pem"
    private val context: SSLContext

    init {
        val store = File(dir, "$name.p12")
        val keytool = ProcessBuilder(
            "${System.getProperty("java.home")}/bin/keytool", "-genkeypair", "-alias", name, "-keyalg", "EC", "-groupname",
            "secp256r1", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
            "-keystore", store.path, "-storetype", "PKCS12", "-storepass", "changeit",
        ).redirectErrorStream(true).start()
        val output = keytool.inputStream.readAllBytes().decodeToString()
        check(keytool.waitFor() == 0) { output }
        val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, "changeit".toCharArray()) } }
        val certificate = keys.getCertificate(name) as X509Certificate
        File(chain).writeText(pem("CERTIFICATE", certificate.encoded))
        File(key).writeText(pem("PRIVATE KEY", (keys.getKey(name, "changeit".toCharArray()) as PrivateKey).encoded))
        val trusted = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry(name, certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
        context = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    }

    fun config(protocols: List<String> = emptyList(), library: String = "libssl.so.3") = TlsConfig(chain, key, protocols, library)

    // Over [raw] when given, which the caller can then write to past TLS.
    fun connect(
        port: Int,
        alpn: List<String>? = null,
        protocols: Array<String>? = null,
        groups: Array<String>? = null,
        raw: Socket? = null,
    ): SSLSocket {
        val socket = if (raw == null) context.socketFactory.createSocket("localhost", port)
        else context.socketFactory.createSocket(raw, "localhost", port, true)
        return (socket as SSLSocket).apply {
            soTimeout = 5000
            sslParameters = sslParameters.also {
                it.endpointIdentificationAlgorithm = "HTTPS"
                if (alpn != null) it.applicationProtocols = alpn.toTypedArray()
                if (protocols != null) it.protocols = protocols
                if (groups != null) it.namedGroups = groups
            }
            startHandshake()
        }
    }

    private fun pem(type: String, der: ByteArray) =
        "-----BEGIN $type-----\n${Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)}\n-----END $type-----\n"
}

// Forwards one connection to [target]: what the client sends in pieces of [piece] bytes a millisecond apart, and what
// the server sends as it comes, keeping a copy. With [gather], what the client sends within 50 ms goes in one write.
private class Proxy(target: Int, piece: Int, gather: Boolean = false) : AutoCloseable {
    private val listener = ServerSocket(0)
    val port: Int get() = listener.localPort
    private val fromServer = ByteArrayOutputStream()
    private val relays = ArrayList<Thread>()

    init {
        relays += thread(isDaemon = true) {
            val client = listener.accept().apply { tcpNoDelay = true }
            val server = Socket("127.0.0.1", target).apply { tcpNoDelay = true }
            val down = thread(isDaemon = true) {
                val buffer = ByteArray(65536)
                while (true) {
                    val n = server.getInputStream().read(buffer)
                    if (n < 0) break
                    synchronized(fromServer) { fromServer.write(buffer, 0, n) }
                    client.getOutputStream().write(buffer, 0, n)
                }
                client.shutdownOutput()
            }
            val buffer = ByteArray(65536)
            try {
                while (true) {
                    var n = client.getInputStream().read(buffer)
                    if (n < 0) break
                    if (gather) {
                        Thread.sleep(50)
                        val more = minOf(client.getInputStream().available(), buffer.size - n)
                        if (more > 0) n += client.getInputStream().read(buffer, n, more)
                    }
                    for (at in 0 until n step piece) {
                        server.getOutputStream().write(buffer, at, minOf(piece, n - at))
                        if (piece < 1024) Thread.sleep(1)
                    }
                }
                server.shutdownOutput()
            } catch (_: java.io.IOException) {
            }
            down.join()
            client.close()
            server.close()
        }
    }

    // The content types of the TLS records the server sent, once the connection has ended.
    fun recordTypes(): List<Int> {
        relays.forEach { it.join(5000) }
        return recordTypesSoFar()
    }

    // Those of the whole records it has sent so far.
    fun recordTypesSoFar(): List<Int> {
        val bytes = synchronized(fromServer) { fromServer.toByteArray() }
        val types = ArrayList<Int>()
        var at = 0
        while (at + 5 <= bytes.size) {
            val end = at + 5 + (((bytes[at + 3].toInt() and 0xFF) shl 8) or (bytes[at + 4].toInt() and 0xFF))
            if (end > bytes.size) break
            types += bytes[at].toInt() and 0xFF
            at = end
        }
        return types
    }

    override fun close() {
        listener.close()
    }
}
