package uring.http

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpClient.Version.HTTP_1_1
import java.net.http.HttpClient.Version.HTTP_2
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import uring.Server
import uring.TlsConfig
import uring.UringConfig
import java.net.http.HttpRequest as ClientRequest

private const val PORT = 18185
private val PLAINTEXT = "/plaintext".encodeToByteArray()
private val LARGE = "/large".encodeToByteArray()
private val SLOW = "/slow".encodeToByteArray()
private val ECHO = "/echo".encodeToByteArray()
private val TEXT = "text/plain".encodeToByteArray()
private val HELLO = "Hello, World!".encodeToByteArray()
private val BODY = ByteArray(300_000) { (it % 251).toByte() }

// HTTP over TLS with the JDK's client: ALPN chooses HTTP/2 or HTTP/1.1 on one port, streams at once, bodies of many
// records, HEAD, and a stop that lets the requests in flight finish. Run by scripts/check-uring.sh.
fun main() {
    val dir = Files.createTempDirectory("https").toFile()
    val trust = certificate(dir)
    val err = System.err
    val reports = ByteArrayOutputStream()
    System.setErr(PrintStream(reports, true))
    val tls = TlsConfig("$dir/chain.pem", "$dir/key.pem", HTTP_APPLICATION_PROTOCOLS)
    val server = Server(UringConfig(port = PORT, threads = 2, tls = tls)) {
        it.serveHttp { request, response ->
            when {
                request.pathEquals(PLAINTEXT) -> response.respond(200, TEXT, HELLO)
                request.pathEquals(LARGE) -> response.respond(200, null, BODY)
                request.pathEquals(ECHO) -> response.respond(200, null, request.readBody())
                request.pathEquals(SLOW) -> {
                    delay(300)
                    response.respond(200, null, "slow".encodeToByteArray())
                }
                else -> response.respond(404, null, ByteArray(0))
            }
        }
    }
    runBlocking { server.start() }
    try {
        client(trust, HTTP_2).use { h2 ->
            client(trust, HTTP_1_1).use { h1 ->
                alpnChooses(h2, h1)
                streamsAtOnce(h2)
                largeBodies(h2, h1)
                uploads(h2, h1)
                head(h2, h1)
                stopLetsRequestsFinish(server, h2, h1)
            }
        }
    } finally {
        System.setErr(err)
    }
    check(reports.size() == 0) { "reported: $reports" }
    dir.deleteRecursively()
    println("HTTPS checks passed")
}

private fun alpnChooses(h2: HttpClient, h1: HttpClient) {
    for ((client, version) in listOf(h2 to HTTP_2, h1 to HTTP_1_1)) {
        val response = client.send(get("/plaintext"), BodyHandlers.ofString())
        check(response.statusCode() == 200 && response.body() == "Hello, World!" && response.version() == version) {
            "$version: ${response.version()} ${response.statusCode()} ${response.body()}"
        }
    }
}

// Batches below the hundred streams a connection may run.
private fun streamsAtOnce(h2: HttpClient) = repeat(5) {
    val responses = List(90) { h2.sendAsync(get("/plaintext"), BodyHandlers.ofString()) }
    CompletableFuture.allOf(*responses.toTypedArray()).get(10, TimeUnit.SECONDS)
    for (response in responses.map { it.get() }) {
        check(response.statusCode() == 200 && response.body() == "Hello, World!" && response.version() == HTTP_2)
    }
}

private fun largeBodies(h2: HttpClient, h1: HttpClient) {
    for (client in listOf(h2, h1)) {
        val responses = List(4) { client.sendAsync(get("/large"), BodyHandlers.ofByteArray()) }
        for (response in responses.map { it.get(10, TimeUnit.SECONDS) }) {
            check(response.statusCode() == 200 && response.body().contentEquals(BODY)) { "${response.version()}" }
        }
    }
}

// Bodies of a length and of none said ahead, which HTTP/1.1 sends chunked; several at once on one HTTP/2 connection,
// past its window; and one above the limit of 1 MiB.
private fun uploads(h2: HttpClient, h1: HttpClient) {
    for (client in listOf(h2, h1)) {
        for (body in listOf(ByteArray(0), "x".encodeToByteArray(), BODY)) {
            val publishers = listOf(
                ClientRequest.BodyPublishers.ofByteArray(body),
                ClientRequest.BodyPublishers.ofInputStream { body.inputStream() },
            )
            for (publisher in publishers) {
                val request = ClientRequest.newBuilder(uri("/echo")).POST(publisher).timeout(Duration.ofSeconds(10)).build()
                val responses = List(4) { client.sendAsync(request, BodyHandlers.ofByteArray()) }
                for (response in responses.map { it.get(10, TimeUnit.SECONDS) }) {
                    check(response.statusCode() == 200 && response.body().contentEquals(body)) {
                        "${response.version()} ${response.statusCode()}: ${response.body().size} of ${body.size}"
                    }
                }
            }
        }
        val tooLarge = ClientRequest.newBuilder(uri("/echo")).POST(ClientRequest.BodyPublishers.ofByteArray(ByteArray(2 shl 20)))
            .timeout(Duration.ofSeconds(10)).build()
        val response = client.send(tooLarge, BodyHandlers.ofString())
        check(response.statusCode() == 413) { "${response.version()} ${response.statusCode()}" }
    }
}

private fun head(h2: HttpClient, h1: HttpClient) {
    for (client in listOf(h2, h1)) {
        val request = ClientRequest.newBuilder(uri("/plaintext")).method("HEAD", ClientRequest.BodyPublishers.noBody()).build()
        val response = client.send(request, BodyHandlers.ofByteArray())
        check(response.statusCode() == 200 && response.body().isEmpty()) { "${response.version()}" }
        check(response.headers().firstValue("content-length").orElse(null) == "13") { "${response.version()}" }
    }
}

// The requests in flight get their responses; the server then takes no connections. The JDK's client before 24 ends
// every stream on a GOAWAY, its last stream id aside (JDK-8335181), so HTTP/2 is left to Http2Checks there.
private fun stopLetsRequestsFinish(server: Server, h2: HttpClient, h1: HttpClient) {
    val clients = if (Runtime.version().feature() >= 24) listOf(h2, h1) else listOf(h1)
    val slow = clients.map { it.sendAsync(get("/slow"), BodyHandlers.ofString()) }
    Thread.sleep(100)
    check(runBlocking { server.stop(5.seconds) })
    for (response in slow.map { it.get(5, TimeUnit.SECONDS) }) {
        check(response.statusCode() == 200 && response.body() == "slow") { "${response.version()} ${response.statusCode()}" }
    }
    check(runCatching { java.net.Socket("127.0.0.1", PORT).close() }.isFailure)
}

private fun uri(path: String) = URI("https://localhost:$PORT$path")

private fun get(path: String) = ClientRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(10)).build()

internal fun client(trust: SSLContext, version: HttpClient.Version) =
    HttpClient.newBuilder().version(version).sslContext(trust).connectTimeout(Duration.ofSeconds(5)).build()

// An ECDSA P-256 certificate for localhost from keytool, as PEM files in [dir], and a context that trusts it.
internal fun certificate(dir: File): SSLContext {
    val store = File(dir, "server.p12")
    val keytool = ProcessBuilder(
        "${System.getProperty("java.home")}/bin/keytool", "-genkeypair", "-alias", "server", "-keyalg", "EC",
        "-groupname", "secp256r1", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
        "-keystore", store.path, "-storetype", "PKCS12", "-storepass", "changeit",
    ).redirectErrorStream(true).start()
    val output = keytool.inputStream.readAllBytes().decodeToString()
    check(keytool.waitFor() == 0) { output }
    val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, "changeit".toCharArray()) } }
    val certificate = keys.getCertificate("server") as X509Certificate
    val pem = { type: String, der: ByteArray ->
        "-----BEGIN $type-----\n${Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)}\n-----END $type-----\n"
    }
    File(dir, "chain.pem").writeText(pem("CERTIFICATE", certificate.encoded))
    File(dir, "key.pem").writeText(pem("PRIVATE KEY", (keys.getKey("server", "changeit".toCharArray()) as PrivateKey).encoded))
    val trusted = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("server", certificate)
    }
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
    return SSLContext.getInstance("TLS").apply { init(null, factory.trustManagers, null) }
}
