@file:Suppress("FunctionName")

package uring

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

internal actual object LibSsl {
    actual fun load(library: String): String? = OpenSsl.load(library)

    actual fun OpenSSL_version_num(): Long = OpenSsl.versionNum()
    actual fun TLS_server_method(): Long = OpenSsl.serverMethod()
    actual fun SSL_CTX_new(method: Long): Long = OpenSsl.ctxNew(method)
    actual fun SSL_CTX_free(ctx: Long) = OpenSsl.ctxFree(ctx)
    actual fun SSL_CTX_use_certificate_chain_file(ctx: Long, path: Long): Int = OpenSsl.ctxChainFile(ctx, path)
    actual fun SSL_CTX_use_PrivateKey_file(ctx: Long, path: Long, type: Int): Int = OpenSsl.ctxKeyFile(ctx, path, type)
    actual fun SSL_CTX_check_private_key(ctx: Long): Int = OpenSsl.ctxCheckKey(ctx)
    actual fun SSL_CTX_ctrl(ctx: Long, cmd: Int, larg: Long, parg: Long): Long = OpenSsl.ctxCtrl(ctx, cmd, larg, parg)
    actual fun SSL_CTX_set_options(ctx: Long, options: Long): Long = OpenSsl.ctxOptions(ctx, options)
    actual fun SSL_CTX_set_cipher_list(ctx: Long, list: Long): Int = OpenSsl.ctxCiphers(ctx, list)
    actual fun setAlpnCallback(ctx: Long, arg: Long) = OpenSsl.ctxAlpn(ctx, Alpn.stub, arg)

    actual fun SSL_new(ctx: Long): Long = OpenSsl.sslNew(ctx)
    actual fun SSL_free(ssl: Long) = OpenSsl.sslFree(ssl)
    actual fun SSL_set_bio(ssl: Long, rbio: Long, wbio: Long) = OpenSsl.setBio(ssl, rbio, wbio)
    actual fun SSL_set_accept_state(ssl: Long) = OpenSsl.acceptState(ssl)
    actual fun SSL_do_handshake(ssl: Long): Int = OpenSsl.handshake(ssl)
    actual fun SSL_read(ssl: Long, buffer: Long, length: Int): Int = OpenSsl.read(ssl, buffer, length)
    actual fun SSL_write(ssl: Long, buffer: Long, length: Int): Int = OpenSsl.write(ssl, buffer, length)
    actual fun SSL_get_error(ssl: Long, result: Int): Int = OpenSsl.getError(ssl, result)
    actual fun SSL_has_pending(ssl: Long): Int = OpenSsl.hasPending(ssl)
    actual fun SSL_shutdown(ssl: Long): Int = OpenSsl.shutdown(ssl)
    actual fun SSL_get0_alpn_selected(ssl: Long, data: Long, length: Long) = OpenSsl.alpnSelected(ssl, data, length)

    actual fun newMemoryBio(): Long = OpenSsl.newMemoryBio()
    actual fun BIO_write(bio: Long, buffer: Long, length: Int): Int = OpenSsl.bioWrite(bio, buffer, length)
    actual fun BIO_read(bio: Long, buffer: Long, length: Int): Int = OpenSsl.bioRead(bio, buffer, length)
    actual fun BIO_ctrl(bio: Long, cmd: Int, larg: Long, parg: Long): Long = OpenSsl.bioCtrl(bio, cmd, larg, parg)

    actual fun ERR_clear_error() = OpenSsl.errClear()
    actual fun ERR_get_error(): Long = OpenSsl.errGet()
    actual fun ERR_error_string_n(error: Long, buffer: Long, length: Long) = OpenSsl.errString(error, buffer, length)
}

// OpenSSL calls [selectProtocol] through an upcall stub, which lives as long as the process.
private object Alpn {
    @JvmStatic
    fun select(ssl: Long, out: Long, outLength: Long, input: Long, inputLength: Int, arg: Long): Int =
        selectProtocol(out, outLength, input, inputLength, arg)

    val stub: Long by lazy {
        val long = Long::class.javaPrimitiveType
        val type = MethodType.methodType(Int::class.javaPrimitiveType, long, long, long, long, Int::class.javaPrimitiveType, long)
        val target = MethodHandles.lookup().findStatic(Alpn::class.java, "select", type)
        val descriptor = FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_LONG)
        Linker.nativeLinker().upcallStub(target, descriptor, Arena.global()).address()
    }
}
