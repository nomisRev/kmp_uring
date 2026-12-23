@file:Suppress("FunctionName")

package uring

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * TLS for a [Server], through the system's OpenSSL 3, which is loaded at run time from [library]: TLS 1.3, and 1.2
 * with ECDHE and AEAD ciphers only, without renegotiation or compression. Sessions resume with tickets. Keys are
 * exchanged over X25519, P-256 or P-384, and X25519MLKEM768 where OpenSSL has it (3.5): not over the finite fields
 * that TLS 1.3 also defines, where a client could make a handshake cost the server a hundred times as much.
 *
 * [certificateChain] and [privateKey] are PEM files: the server's certificate first, then its intermediates. Handshakes
 * run on the rings, so an ECDSA key keeps them cheap: an RSA-2048 signature costs about 30 times as much.
 * [applicationProtocols] are offered by ALPN, the server's preference first; a client that offers others only is
 * refused. One process loads one library: a later server has to name the same.
 *
 * A connection whose handshake has not ended after [handshakeTimeout] is closed, so that peers that connect and send
 * little or nothing do not hold their connections.
 */
class TlsConfig(
    val certificateChain: String,
    val privateKey: String,
    val applicationProtocols: List<String> = emptyList(),
    val library: String = "libssl.so.3",
    val handshakeTimeout: Duration = 10.seconds,
) {
    init {
        require(applicationProtocols.all { it.isNotEmpty() && it.encodeToByteArray().size <= 255 }) {
            "an ALPN protocol has 1 to 255 bytes"
        }
        require(handshakeTimeout.isPositive()) { "the handshake timeout is not positive" }
    }
}

/** libssl's functions, loaded at run time. Pointers travel as addresses. Called on one thread per SSL object. */
internal expect object LibSsl {
    /** Loads [library] and looks up every function: null, or why it could not. */
    fun load(library: String): String?

    fun OpenSSL_version_num(): Long
    fun TLS_server_method(): Long
    fun SSL_CTX_new(method: Long): Long
    fun SSL_CTX_free(ctx: Long)
    fun SSL_CTX_use_certificate_chain_file(ctx: Long, path: Long): Int
    fun SSL_CTX_use_PrivateKey_file(ctx: Long, path: Long, type: Int): Int
    fun SSL_CTX_check_private_key(ctx: Long): Int
    fun SSL_CTX_ctrl(ctx: Long, cmd: Int, larg: Long, parg: Long): Long
    fun SSL_CTX_set_options(ctx: Long, options: Long): Long
    fun SSL_CTX_set_cipher_list(ctx: Long, list: Long): Int

    /** Installs [selectProtocol] as the ALPN callback, with [arg] for its last argument. */
    fun setAlpnCallback(ctx: Long, arg: Long)

    fun SSL_new(ctx: Long): Long
    fun SSL_free(ssl: Long)
    fun SSL_set_bio(ssl: Long, rbio: Long, wbio: Long)
    fun SSL_set_accept_state(ssl: Long)
    fun SSL_do_handshake(ssl: Long): Int
    fun SSL_read(ssl: Long, buffer: Long, length: Int): Int
    fun SSL_write(ssl: Long, buffer: Long, length: Int): Int
    fun SSL_get_error(ssl: Long, result: Int): Int
    fun SSL_has_pending(ssl: Long): Int
    fun SSL_shutdown(ssl: Long): Int
    fun SSL_get0_alpn_selected(ssl: Long, data: Long, length: Long)

    /** `BIO_new(BIO_s_mem())` */
    fun newMemoryBio(): Long
    fun BIO_write(bio: Long, buffer: Long, length: Int): Int
    fun BIO_read(bio: Long, buffer: Long, length: Int): Int
    fun BIO_ctrl(bio: Long, cmd: Int, larg: Long, parg: Long): Long

    fun ERR_clear_error()
    fun ERR_get_error(): Long
    fun ERR_error_string_n(error: Long, buffer: Long, length: Long)
}

private const val SSL_FILETYPE_PEM = 1
private const val SSL_ERROR_WANT_READ = 2
private const val SSL_ERROR_WANT_WRITE = 3
private const val SSL_ERROR_ZERO_RETURN = 6
private const val SSL_CTRL_MODE = 33
private const val SSL_CTRL_SET_SESS_CACHE_MODE = 44
private const val SSL_CTRL_SET_GROUPS_LIST = 92
private const val SSL_CTRL_SET_MIN_PROTO_VERSION = 123
private const val SSL_MODE_RELEASE_BUFFERS = 0x10L
private const val SSL_SESS_CACHE_OFF = 0L
private const val SSL_OP_NO_COMPRESSION = 1L shl 17
private const val SSL_OP_NO_RENEGOTIATION = 1L shl 30
private const val TLS1_2_VERSION = 0x0303L
private const val BIO_CTRL_PENDING = 10
private const val SSL_TLSEXT_ERR_OK = 0
private const val SSL_TLSEXT_ERR_ALERT_FATAL = 2

// For TLS 1.2 (RFC 9113, 9.2.2 allows them all for HTTP/2); TLS 1.3 keeps OpenSSL's three suites.
private const val CIPHERS = "ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:ECDHE-ECDSA-AES256-GCM-SHA384:" +
    "ECDHE-RSA-AES256-GCM-SHA384:ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305"

// The groups of key exchange, the first list where OpenSSL knows the post-quantum hybrid (3.5).
private val GROUPS = listOf("X25519MLKEM768:X25519:P-256:P-384", "X25519:P-256:P-384")

// The largest TLS 1.2 record, header included. Ciphertext is taken in until a whole record is there.
private const val MAX_RECORD = 5 + 16384 + 2048

private val loadedLibrary = AtomicReference<String?>(null)

private fun loadLibSsl(library: String) {
    val loaded = loadedLibrary.load()
    if (loaded == library) return
    if (loaded != null) throw UringException("TLS uses $loaded in this process, so it cannot use $library")
    LibSsl.load(library)?.let { throw UringException("cannot load $library: $it") }
    val version = LibSsl.OpenSSL_version_num()
    if (version ushr 28 < 3) throw UringException("$library is OpenSSL ${version.toString(16)}: TLS needs OpenSSL 3")
    if (!loadedLibrary.compareAndSet(null, library) && loadedLibrary.load() != library) {
        throw UringException("TLS uses ${loadedLibrary.load()} in this process, so it cannot use $library")
    }
}

/** What OpenSSL's error queue holds, which it empties. */
private fun openSslErrors(): String {
    val buffer = NativeMemory.allocate(4096)
    try {
        val errors = ArrayList<String>()
        while (true) {
            val error = LibSsl.ERR_get_error()
            if (error == 0L) break
            if (memoryChecked) memoryUsed(buffer, 256, write = true)
            LibSsl.ERR_error_string_n(error, buffer, 256)
            var n = 0
            while (n < 256 && getByte(buffer + n) != 0.toByte()) n++
            errors.add(ByteArray(n).also { copyFromNative(buffer, it, 0, n) }.decodeToString())
        }
        return if (errors.isEmpty()) "no error recorded" else errors.joinToString("; ")
    } finally {
        NativeMemory.free(buffer, 4096)
    }
}

private inline fun <T> withCString(text: String, block: (Long) -> T): T {
    val bytes = text.encodeToByteArray()
    val size = bytes.size + 1L
    val address = NativeMemory.allocate(size)
    try {
        copyToNative(bytes, 0, address, bytes.size)
        putByte(address + bytes.size, 0)
        return block(address)
    } finally {
        NativeMemory.free(address, size)
    }
}

/**
 * One SSL_CTX for all rings of a server, until [Server.reloadCertificate] makes another. Each ring holds a reference to
 * the one its new handshakes use, and each connection's session to the one it was made with; the last [release] frees
 * it.
 */
internal class TlsContext private constructor(
    private val ctx: Long,
    private val protocols: List<String>,
    // The protocols in ALPN's wire format, then a zero: the argument of the callback.
    private val wire: Long,
    private val wireSize: Long,
    val handshakeMillis: Long,
) {
    private val protocolBytes = protocols.map { it.encodeToByteArray() }
    private val references = AtomicInt(1)

    fun retain(): TlsContext = also { references.incrementAndFetch() }

    fun release() {
        if (references.decrementAndFetch() != 0) return
        LibSsl.SSL_CTX_free(ctx)
        if (wire != 0L) NativeMemory.free(wire, wireSize)
    }

    fun newSsl(): Long = LibSsl.SSL_new(ctx)

    /** The configured protocol whose bytes are the [length] at [address]: no new String per connection. */
    fun protocolOf(address: Long, length: Int): String? {
        for (i in protocolBytes.indices) {
            val bytes = protocolBytes[i]
            if (bytes.size != length) continue
            var j = 0
            while (j < length && getByte(address + j) == bytes[j]) j++
            if (j == length) return protocols[i]
        }
        return null
    }

    companion object {
        /** Loads the library, the certificate chain and the key: [UringException] with OpenSSL's reasons when it cannot. */
        fun create(config: TlsConfig): TlsContext {
            loadLibSsl(config.library)
            LibSsl.ERR_clear_error()
            val ctx = LibSsl.SSL_CTX_new(LibSsl.TLS_server_method())
            if (ctx == 0L) throw UringException("SSL_CTX_new failed: ${openSslErrors()}")
            var wire = 0L
            var wireSize = 0L
            try {
                fun ensure(ok: Boolean, what: String) {
                    if (!ok) throw UringException("$what: ${openSslErrors()}")
                }
                ensure(LibSsl.SSL_CTX_ctrl(ctx, SSL_CTRL_SET_MIN_PROTO_VERSION, TLS1_2_VERSION, 0) == 1L, "TLS 1.2 as the least version")
                LibSsl.SSL_CTX_set_options(ctx, SSL_OP_NO_RENEGOTIATION or SSL_OP_NO_COMPRESSION)
                // Buffers are given back while a connection idles, and the session cache is left to tickets, which
                // need no lock shared by the rings.
                LibSsl.SSL_CTX_ctrl(ctx, SSL_CTRL_MODE, SSL_MODE_RELEASE_BUFFERS, 0)
                LibSsl.SSL_CTX_ctrl(ctx, SSL_CTRL_SET_SESS_CACHE_MODE, SSL_SESS_CACHE_OFF, 0)
                ensure(withCString(CIPHERS) { LibSsl.SSL_CTX_set_cipher_list(ctx, it) } == 1, "ciphers")
                ensure(GROUPS.any { groups ->
                    LibSsl.ERR_clear_error()
                    withCString(groups) { LibSsl.SSL_CTX_ctrl(ctx, SSL_CTRL_SET_GROUPS_LIST, 0, it) } == 1L
                }, "groups ${GROUPS.last()}")
                ensure(withCString(config.certificateChain) { LibSsl.SSL_CTX_use_certificate_chain_file(ctx, it) } == 1,
                    "certificate chain ${config.certificateChain}")
                ensure(withCString(config.privateKey) { LibSsl.SSL_CTX_use_PrivateKey_file(ctx, it, SSL_FILETYPE_PEM) } == 1,
                    "private key ${config.privateKey}")
                ensure(LibSsl.SSL_CTX_check_private_key(ctx) == 1, "the private key does not match the certificate")
                if (config.applicationProtocols.isNotEmpty()) {
                    val encoded = config.applicationProtocols.map { it.encodeToByteArray() }
                    wireSize = encoded.sumOf { it.size + 1 } + 1L
                    wire = NativeMemory.allocate(wireSize)
                    var at = wire
                    for (bytes in encoded) {
                        putByte(at, bytes.size.toByte())
                        copyToNative(bytes, 0, at + 1, bytes.size)
                        at += bytes.size + 1
                    }
                    putByte(at, 0)
                    LibSsl.setAlpnCallback(ctx, wire)
                }
                return TlsContext(ctx, config.applicationProtocols, wire, wireSize, config.handshakeTimeout.inWholeMilliseconds.coerceAtLeast(1))
            } catch (failure: Throwable) {
                LibSsl.SSL_CTX_free(ctx)
                if (wire != 0L) NativeMemory.free(wire, wireSize)
                throw failure
            }
        }
    }
}

/**
 * OpenSSL's ALPN callback: picks the first of the server's protocols, at [arg], that the client offers among the
 * [inputLength] bytes at [input] (RFC 7301, 3.2). It must not throw: it runs inside OpenSSL.
 */
internal fun selectProtocol(out: Long, outLength: Long, input: Long, inputLength: Int, arg: Long): Int {
    if (!memoryChecked) return select(out, outLength, input, inputLength, arg)
    // OpenSSL lends the client's list and the two results for the call.
    memoryOpened(input, inputLength.toLong(), "the protocols the client offers")
    memoryOpened(out, 8, "OpenSSL's result")
    memoryOpened(outLength, 1, "OpenSSL's result length")
    val result = select(out, outLength, input, inputLength, arg)
    memoryClosed(input, inputLength.toLong(), "OpenSSL's")
    memoryClosed(out, 8, "OpenSSL's")
    memoryClosed(outLength, 1, "OpenSSL's")
    return result
}

private fun select(out: Long, outLength: Long, input: Long, inputLength: Int, arg: Long): Int {
    var server = arg
    while (true) {
        val length = getByte(server).toInt() and 0xFF
        if (length == 0) return SSL_TLSEXT_ERR_ALERT_FATAL
        var at = 0
        while (at < inputLength) {
            val offered = getByte(input + at).toInt() and 0xFF
            if (at + 1 + offered > inputLength) break
            if (offered == length) {
                var j = 0
                while (j < length && getByte(input + at + 1 + j) == getByte(server + 1 + j)) j++
                if (j == length) {
                    putLong(out, input + at + 1)
                    putByte(outLength, length.toByte())
                    return SSL_TLSEXT_ERR_OK
                }
            }
            at += 1 + offered
        }
        server += 1 + length
    }
}

/**
 * The TLS state of one connection: an SSL object between two memory BIOs. The ring does the socket's I/O; OpenSSL
 * only reads the ciphertext it is given and writes the ciphertext to send. Buffers come from the ring's pool while
 * they hold something.
 */
internal class TlsSession(private val context: TlsContext, private val proactor: Proactor) {
    private val ssl: Long = context.newSsl()
    private val rbio: Long
    private val wbio: Long

    init {
        if (ssl == 0L) throw UringException("SSL_new failed: ${openSslErrors()}")
        rbio = LibSsl.newMemoryBio()
        wbio = LibSsl.newMemoryBio()
        if (rbio == 0L || wbio == 0L) {
            LibSsl.SSL_free(ssl)
            throw UringException("BIO_new failed: ${openSslErrors()}")
        }
        // The SSL object owns them from here, and frees them with itself.
        LibSsl.SSL_set_bio(ssl, rbio, wbio)
        LibSsl.SSL_set_accept_state(ssl)
        // OpenSSL keeps the SSL_CTX for the SSL object, but the ALPN callback reads the protocols the context holds.
        context.retain()
    }

    /** Decrypted input: [plainLength] bytes at [plain]. */
    var plain = 0L
        private set
    var plainLength = 0
        private set
    private var plainCapacity = 0

    /** Encrypted output to send: [cipherLength] bytes at [cipher]. */
    var cipher = 0L
        private set
    var cipherLength = 0
        private set
    private var cipherCapacity = 0

    /** No more input: the peer sent close_notify, or [failure]. */
    var inputEnded = false
        private set

    /** The peer sent close_notify. */
    var closed = false
        private set

    /** Why the input ended, when the peer broke the protocol. */
    var failure: String? = null
        private set

    /** The protocol that ALPN agreed on. */
    var protocol: String? = null
        private set

    /** As much ciphertext is taken in as a whole record needs. */
    val absorbedEnough: Boolean get() = LibSsl.BIO_ctrl(rbio, BIO_CTRL_PENDING, 0, 0) >= MAX_RECORD

    fun absorb(address: Long, length: Int) {
        if (inputEnded) return
        if (memoryChecked) memoryUsed(address, length.toLong(), write = false)
        if (LibSsl.BIO_write(rbio, address, length) != length) fail("BIO_write")
    }

    /** Input that needs no more from the peer: plaintext, or ciphertext not decrypted yet. */
    fun hasPendingInput(): Boolean = LibSsl.SSL_has_pending(ssl) == 1 || LibSsl.BIO_ctrl(rbio, BIO_CTRL_PENDING, 0, 0) > 0

    /** A step of the handshake with what was absorbed: [HANDSHAKE_DONE], [HANDSHAKE_WANTS_INPUT] or [HANDSHAKE_FAILED]. */
    fun handshake(): Int {
        LibSsl.ERR_clear_error()
        val result = LibSsl.SSL_do_handshake(ssl)
        if (result == 1) {
            val out = proactor.tlsScratch
            putLong(out, 0)
            putInt(out + 8, 0)
            if (memoryChecked) memoryUsed(out, 12, write = true)
            LibSsl.SSL_get0_alpn_selected(ssl, out, out + 8)
            val data = getLong(out)
            if (data != 0L) {
                val length = getInt(out + 8)
                if (memoryChecked) memoryOpened(data, length.toLong(), "the protocol OpenSSL chose")
                protocol = context.protocolOf(data, length)
                if (memoryChecked) memoryClosed(data, length.toLong(), "OpenSSL's")
            }
            return HANDSHAKE_DONE
        }
        val error = LibSsl.SSL_get_error(ssl, result)
        if (error == SSL_ERROR_WANT_READ || error == SSL_ERROR_WANT_WRITE) return HANDSHAKE_WANTS_INPUT
        LibSsl.ERR_clear_error()
        return HANDSHAKE_FAILED
    }

    /** Decrypts into [plain]: true with plaintext or once the input has ended, false when it needs more ciphertext. */
    fun decrypt(): Boolean {
        if (inputEnded) return true
        if (plain == 0L) {
            plain = proactor.takeWriteBuffer()
            plainCapacity = proactor.writeBufferSize
        }
        LibSsl.ERR_clear_error()
        if (memoryChecked) memoryUsed(plain, plainCapacity.toLong(), write = true)
        val n = LibSsl.SSL_read(ssl, plain, plainCapacity)
        if (n > 0) {
            plainLength = n
            return true
        }
        releasePlain()
        when (LibSsl.SSL_get_error(ssl, n)) {
            SSL_ERROR_WANT_READ, SSL_ERROR_WANT_WRITE -> return false
            SSL_ERROR_ZERO_RETURN -> {
                closed = true
                inputEnded = true
            }
            else -> fail("SSL_read")
        }
        return true
    }

    fun releasePlain() {
        plainLength = 0
        if (plain != 0L) {
            proactor.giveWriteBuffer(plain, plainCapacity)
            plain = 0
        }
    }

    /** Encrypts all [length] bytes at [address] into the BIO; [TlsException] when OpenSSL cannot. */
    fun encrypt(address: Long, length: Int) {
        LibSsl.ERR_clear_error()
        if (memoryChecked) memoryUsed(address, length.toLong(), write = false)
        if (LibSsl.SSL_write(ssl, address, length) != length) throw TlsException("SSL_write failed: ${openSslErrors()}")
    }

    /** Queues close_notify. */
    fun closeNotify() {
        LibSsl.ERR_clear_error()
        LibSsl.SSL_shutdown(ssl)
        LibSsl.ERR_clear_error()
    }

    /** OpenSSL has written something to send. */
    val hasOutput: Boolean get() = cipherLength > 0 || LibSsl.BIO_ctrl(wbio, BIO_CTRL_PENDING, 0, 0) > 0

    /** Moves what OpenSSL wrote to the end of [cipher], which no send may be reading: true if there is any to send. */
    fun collectOutput(): Boolean {
        val pending = LibSsl.BIO_ctrl(wbio, BIO_CTRL_PENDING, 0, 0).toInt()
        if (pending > 0) {
            if (cipher == 0L) {
                cipher = proactor.takeWriteBuffer()
                cipherCapacity = proactor.writeBufferSize
            }
            if (cipherLength + pending > cipherCapacity) {
                val capacity = maxOf(cipherCapacity * 2L, cipherLength.toLong() + pending).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val bigger = Linux.allocate(capacity.toLong())
                copyMemory(cipher, bigger, cipherLength)
                proactor.giveWriteBuffer(cipher, cipherCapacity)
                cipher = bigger
                cipherCapacity = capacity
            }
            if (memoryChecked) memoryUsed(cipher + cipherLength, pending.toLong(), write = true)
            check(LibSsl.BIO_read(wbio, cipher + cipherLength, pending) == pending)
            cipherLength += pending
        }
        return cipherLength > 0
    }

    /** All of [cipher] was sent: what OpenSSL wrote meanwhile takes its place. True if there is any. */
    fun nextOutput(): Boolean {
        cipherLength = 0
        return collectOutput()
    }

    fun sent() {
        cipherLength = 0
        if (cipher != 0L) {
            proactor.giveWriteBuffer(cipher, cipherCapacity)
            cipher = 0
        }
    }

    fun free() {
        LibSsl.SSL_free(ssl)
        context.release()
        releasePlain()
        sent()
    }

    private fun fail(what: String) {
        failure = "$what failed: ${openSslErrors()}"
        inputEnded = true
    }

    companion object {
        const val HANDSHAKE_DONE = 0
        const val HANDSHAKE_WANTS_INPUT = 1
        const val HANDSHAKE_FAILED = 2
    }
}
