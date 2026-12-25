@file:Suppress("FunctionName")

package uring

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.toLong
import uring.ssl.u_dlerror
import uring.ssl.u_dlopen
import uring.ssl.u_dlsym
import uring.ssl.u_i_p
import uring.ssl.u_i_pi
import uring.ssl.u_i_pp
import uring.ssl.u_i_ppi
import uring.ssl.u_l_pilp
import uring.ssl.u_p
import uring.ssl.u_p_p
import uring.ssl.u_u
import uring.ssl.u_u_pu
import uring.ssl.u_v
import uring.ssl.u_v_p
import uring.ssl.u_v_ppp
import uring.ssl.u_v_upz

// The addresses of libssl's functions, from dlsym. Set once by load, before any ring runs a TLS connection.
internal actual object LibSsl {
    private var versionNum = 0L
    private var serverMethod = 0L
    private var ctxNew = 0L
    private var ctxFree = 0L
    private var ctxChainFile = 0L
    private var ctxKeyFile = 0L
    private var ctxCheckKey = 0L
    private var ctxCtrl = 0L
    private var ctxOptions = 0L
    private var ctxCiphers = 0L
    private var ctxAlpn = 0L
    private var sslNew = 0L
    private var sslFree = 0L
    private var setBio = 0L
    private var acceptState = 0L
    private var handshake = 0L
    private var read = 0L
    private var write = 0L
    private var getError = 0L
    private var hasPending = 0L
    private var shutdown = 0L
    private var alpnSelected = 0L
    private var bioSMem = 0L
    private var bioNew = 0L
    private var bioWrite = 0L
    private var bioRead = 0L
    private var bioCtrl = 0L
    private var errClear = 0L
    private var errGet = 0L
    private var errString = 0L

    actual fun load(library: String): String? {
        val handle = u_dlopen(library)
        if (handle == 0L) return u_dlerror()?.toKString() ?: "dlopen failed"
        var missing: String? = null
        fun find(name: String): Long = u_dlsym(handle, name).also { if (it == 0L && missing == null) missing = name }
        versionNum = find("OpenSSL_version_num")
        serverMethod = find("TLS_server_method")
        ctxNew = find("SSL_CTX_new")
        ctxFree = find("SSL_CTX_free")
        ctxChainFile = find("SSL_CTX_use_certificate_chain_file")
        ctxKeyFile = find("SSL_CTX_use_PrivateKey_file")
        ctxCheckKey = find("SSL_CTX_check_private_key")
        ctxCtrl = find("SSL_CTX_ctrl")
        ctxOptions = find("SSL_CTX_set_options")
        ctxCiphers = find("SSL_CTX_set_cipher_list")
        ctxAlpn = find("SSL_CTX_set_alpn_select_cb")
        sslNew = find("SSL_new")
        sslFree = find("SSL_free")
        setBio = find("SSL_set_bio")
        acceptState = find("SSL_set_accept_state")
        handshake = find("SSL_do_handshake")
        read = find("SSL_read")
        write = find("SSL_write")
        getError = find("SSL_get_error")
        hasPending = find("SSL_has_pending")
        shutdown = find("SSL_shutdown")
        alpnSelected = find("SSL_get0_alpn_selected")
        bioSMem = find("BIO_s_mem")
        bioNew = find("BIO_new")
        bioWrite = find("BIO_write")
        bioRead = find("BIO_read")
        bioCtrl = find("BIO_ctrl")
        errClear = find("ERR_clear_error")
        errGet = find("ERR_get_error")
        errString = find("ERR_error_string_n")
        return missing?.let { "missing function: $it" }
    }

    actual fun OpenSSL_version_num(): Long = u_u(versionNum).toLong()
    actual fun TLS_server_method(): Long = u_p(serverMethod)
    actual fun SSL_CTX_new(method: Long): Long = u_p_p(ctxNew, method)
    actual fun SSL_CTX_free(ctx: Long) = u_v_p(ctxFree, ctx)
    actual fun SSL_CTX_use_certificate_chain_file(ctx: Long, path: Long): Int = u_i_pp(ctxChainFile, ctx, path)
    actual fun SSL_CTX_use_PrivateKey_file(ctx: Long, path: Long, type: Int): Int = u_i_ppi(ctxKeyFile, ctx, path, type)
    actual fun SSL_CTX_check_private_key(ctx: Long): Int = u_i_p(ctxCheckKey, ctx)
    actual fun SSL_CTX_ctrl(ctx: Long, cmd: Int, larg: Long, parg: Long): Long = u_l_pilp(ctxCtrl, ctx, cmd, larg, parg)
    actual fun SSL_CTX_set_options(ctx: Long, options: Long): Long = u_u_pu(ctxOptions, ctx, options.toULong()).toLong()
    actual fun SSL_CTX_set_cipher_list(ctx: Long, list: Long): Int = u_i_pp(ctxCiphers, ctx, list)
    actual fun setAlpnCallback(ctx: Long, arg: Long) = u_v_ppp(ctxAlpn, ctx, alpnCallback.toLong(), arg)

    actual fun SSL_new(ctx: Long): Long = u_p_p(sslNew, ctx)
    actual fun SSL_free(ssl: Long) = u_v_p(sslFree, ssl)
    actual fun SSL_set_bio(ssl: Long, rbio: Long, wbio: Long) = u_v_ppp(setBio, ssl, rbio, wbio)
    actual fun SSL_set_accept_state(ssl: Long) = u_v_p(acceptState, ssl)
    actual fun SSL_do_handshake(ssl: Long): Int = u_i_p(handshake, ssl)
    actual fun SSL_read(ssl: Long, buffer: Long, length: Int): Int = u_i_ppi(read, ssl, buffer, length)
    actual fun SSL_write(ssl: Long, buffer: Long, length: Int): Int = u_i_ppi(write, ssl, buffer, length)
    actual fun SSL_get_error(ssl: Long, result: Int): Int = u_i_pi(getError, ssl, result)
    actual fun SSL_has_pending(ssl: Long): Int = u_i_p(hasPending, ssl)
    actual fun SSL_shutdown(ssl: Long): Int = u_i_p(shutdown, ssl)
    actual fun SSL_get0_alpn_selected(ssl: Long, data: Long, length: Long) = u_v_ppp(alpnSelected, ssl, data, length)

    actual fun newMemoryBio(): Long = u_p_p(bioNew, u_p(bioSMem))
    actual fun BIO_write(bio: Long, buffer: Long, length: Int): Int = u_i_ppi(bioWrite, bio, buffer, length)
    actual fun BIO_read(bio: Long, buffer: Long, length: Int): Int = u_i_ppi(bioRead, bio, buffer, length)
    actual fun BIO_ctrl(bio: Long, cmd: Int, larg: Long, parg: Long): Long = u_l_pilp(bioCtrl, bio, cmd, larg, parg)

    actual fun ERR_clear_error() = u_v(errClear)
    actual fun ERR_get_error(): Long = u_u(errGet).toLong()
    actual fun ERR_error_string_n(error: Long, buffer: Long, length: Long) = u_v_upz(errString, error.toULong(), buffer, length)
}

private val alpnCallback = staticCFunction {
        _: COpaquePointer?, out: COpaquePointer?, outLength: COpaquePointer?, input: COpaquePointer?, inputLength: UInt,
        arg: COpaquePointer? ->
    selectProtocol(out.toLong(), outLength.toLong(), input.toLong(), inputLength.toInt(), arg.toLong())
}
