package uring;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.util.NoSuchElementException;
import static java.lang.foreign.ValueLayout.*;

// libssl's functions, looked up once in the library that load names. Pointers are longs: on the 64-bit Linux ABIs a
// pointer and a long take the same register.
final class OpenSsl {
    private static final Linker LINKER = Linker.nativeLinker();
    private static volatile SymbolLookup library;

    static String load(String name) {
        try {
            library = SymbolLookup.libraryLookup(name, Arena.global());
            H.init();
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        } catch (ExceptionInInitializerError | NoClassDefFoundError e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            return "missing function: " + cause.getMessage();
        }
    }

    private static MethodHandle h(String name, MemoryLayout result, MemoryLayout... arguments) {
        var address = library.find(name).orElseThrow(() -> new NoSuchElementException(name));
        var descriptor = result == null ? FunctionDescriptor.ofVoid(arguments) : FunctionDescriptor.of(result, arguments);
        return LINKER.downcallHandle(address, descriptor);
    }

    private static final class H {
        static void init() {}

        static final MethodHandle VERSION_NUM = h("OpenSSL_version_num", JAVA_LONG);
        static final MethodHandle SERVER_METHOD = h("TLS_server_method", JAVA_LONG);
        static final MethodHandle CTX_NEW = h("SSL_CTX_new", JAVA_LONG, JAVA_LONG);
        static final MethodHandle CTX_FREE = h("SSL_CTX_free", null, JAVA_LONG);
        static final MethodHandle CTX_CHAIN_FILE = h("SSL_CTX_use_certificate_chain_file", JAVA_INT, JAVA_LONG, JAVA_LONG);
        static final MethodHandle CTX_KEY_FILE = h("SSL_CTX_use_PrivateKey_file", JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT);
        static final MethodHandle CTX_CHECK_KEY = h("SSL_CTX_check_private_key", JAVA_INT, JAVA_LONG);
        static final MethodHandle CTX_CTRL = h("SSL_CTX_ctrl", JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_LONG, JAVA_LONG);
        static final MethodHandle CTX_OPTIONS = h("SSL_CTX_set_options", JAVA_LONG, JAVA_LONG, JAVA_LONG);
        static final MethodHandle CTX_CIPHERS = h("SSL_CTX_set_cipher_list", JAVA_INT, JAVA_LONG, JAVA_LONG);
        static final MethodHandle CTX_ALPN = h("SSL_CTX_set_alpn_select_cb", null, JAVA_LONG, JAVA_LONG, JAVA_LONG);
        static final MethodHandle NEW = h("SSL_new", JAVA_LONG, JAVA_LONG);
        static final MethodHandle FREE = h("SSL_free", null, JAVA_LONG);
        static final MethodHandle SET_BIO = h("SSL_set_bio", null, JAVA_LONG, JAVA_LONG, JAVA_LONG);
        static final MethodHandle ACCEPT_STATE = h("SSL_set_accept_state", null, JAVA_LONG);
        static final MethodHandle HANDSHAKE = h("SSL_do_handshake", JAVA_INT, JAVA_LONG);
        static final MethodHandle READ = h("SSL_read", JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT);
        static final MethodHandle WRITE = h("SSL_write", JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT);
        static final MethodHandle GET_ERROR = h("SSL_get_error", JAVA_INT, JAVA_LONG, JAVA_INT);
        static final MethodHandle HAS_PENDING = h("SSL_has_pending", JAVA_INT, JAVA_LONG);
        static final MethodHandle SHUTDOWN = h("SSL_shutdown", JAVA_INT, JAVA_LONG);
        static final MethodHandle ALPN_SELECTED = h("SSL_get0_alpn_selected", null, JAVA_LONG, JAVA_LONG, JAVA_LONG);
        static final MethodHandle BIO_S_MEM = h("BIO_s_mem", JAVA_LONG);
        static final MethodHandle BIO_NEW = h("BIO_new", JAVA_LONG, JAVA_LONG);
        static final MethodHandle BIO_WRITE = h("BIO_write", JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT);
        static final MethodHandle BIO_READ = h("BIO_read", JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT);
        static final MethodHandle BIO_CTRL = h("BIO_ctrl", JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_LONG, JAVA_LONG);
        static final MethodHandle ERR_CLEAR = h("ERR_clear_error", null);
        static final MethodHandle ERR_GET = h("ERR_get_error", JAVA_LONG);
        static final MethodHandle ERR_STRING = h("ERR_error_string_n", null, JAVA_LONG, JAVA_LONG, JAVA_LONG);
    }

    static long versionNum() throws Throwable { return (long) H.VERSION_NUM.invokeExact(); }
    static long serverMethod() throws Throwable { return (long) H.SERVER_METHOD.invokeExact(); }
    static long ctxNew(long method) throws Throwable { return (long) H.CTX_NEW.invokeExact(method); }
    static void ctxFree(long ctx) throws Throwable { H.CTX_FREE.invokeExact(ctx); }
    static int ctxChainFile(long ctx, long path) throws Throwable { return (int) H.CTX_CHAIN_FILE.invokeExact(ctx, path); }
    static int ctxKeyFile(long ctx, long path, int type) throws Throwable {
        return (int) H.CTX_KEY_FILE.invokeExact(ctx, path, type);
    }
    static int ctxCheckKey(long ctx) throws Throwable { return (int) H.CTX_CHECK_KEY.invokeExact(ctx); }
    static long ctxCtrl(long ctx, int cmd, long larg, long parg) throws Throwable {
        return (long) H.CTX_CTRL.invokeExact(ctx, cmd, larg, parg);
    }
    static long ctxOptions(long ctx, long options) throws Throwable { return (long) H.CTX_OPTIONS.invokeExact(ctx, options); }
    static int ctxCiphers(long ctx, long list) throws Throwable { return (int) H.CTX_CIPHERS.invokeExact(ctx, list); }
    static void ctxAlpn(long ctx, long callback, long arg) throws Throwable { H.CTX_ALPN.invokeExact(ctx, callback, arg); }
    static long sslNew(long ctx) throws Throwable { return (long) H.NEW.invokeExact(ctx); }
    static void sslFree(long ssl) throws Throwable { H.FREE.invokeExact(ssl); }
    static void setBio(long ssl, long rbio, long wbio) throws Throwable { H.SET_BIO.invokeExact(ssl, rbio, wbio); }
    static void acceptState(long ssl) throws Throwable { H.ACCEPT_STATE.invokeExact(ssl); }
    static int handshake(long ssl) throws Throwable { return (int) H.HANDSHAKE.invokeExact(ssl); }
    static int read(long ssl, long buffer, int n) throws Throwable { return (int) H.READ.invokeExact(ssl, buffer, n); }
    static int write(long ssl, long buffer, int n) throws Throwable { return (int) H.WRITE.invokeExact(ssl, buffer, n); }
    static int getError(long ssl, int result) throws Throwable { return (int) H.GET_ERROR.invokeExact(ssl, result); }
    static int hasPending(long ssl) throws Throwable { return (int) H.HAS_PENDING.invokeExact(ssl); }
    static int shutdown(long ssl) throws Throwable { return (int) H.SHUTDOWN.invokeExact(ssl); }
    static void alpnSelected(long ssl, long data, long length) throws Throwable {
        H.ALPN_SELECTED.invokeExact(ssl, data, length);
    }
    static long newMemoryBio() throws Throwable { return (long) H.BIO_NEW.invokeExact((long) H.BIO_S_MEM.invokeExact()); }
    static int bioWrite(long bio, long buffer, int n) throws Throwable { return (int) H.BIO_WRITE.invokeExact(bio, buffer, n); }
    static int bioRead(long bio, long buffer, int n) throws Throwable { return (int) H.BIO_READ.invokeExact(bio, buffer, n); }
    static long bioCtrl(long bio, int cmd, long larg, long parg) throws Throwable {
        return (long) H.BIO_CTRL.invokeExact(bio, cmd, larg, parg);
    }
    static void errClear() throws Throwable { H.ERR_CLEAR.invokeExact(); }
    static long errGet() throws Throwable { return (long) H.ERR_GET.invokeExact(); }
    static void errString(long error, long buffer, long length) throws Throwable {
        H.ERR_STRING.invokeExact(error, buffer, length);
    }
}
