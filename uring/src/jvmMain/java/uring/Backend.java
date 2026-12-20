package uring;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Objects;
import sun.misc.Unsafe;

final class Backend {
    private static final Unsafe U;
    private static final long BASE = Unsafe.ARRAY_BYTE_BASE_OFFSET;

    static {
        try {
            var field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            U = (Unsafe) field.get(null);
            var arch = switch (System.getProperty("os.arch")) {
                case "amd64", "x86_64" -> "x86_64";
                case "aarch64", "arm64" -> "aarch64";
                default -> throw new UnsupportedOperationException("Unsupported CPU");
            };
            var path = Files.createTempFile("uring-", ".so");
            try (var lib = Backend.class.getResourceAsStream("/uring/linux-" + arch + ".so")) {
                if (lib == null) throw new IOException("Missing JNI shim for " + arch);
                try (var out = Files.newOutputStream(path)) {
                    lib.transferTo(out);
                }
                System.load(path.toString());
            } finally {
                Files.deleteIfExists(path);
            }
        } catch (ReflectiveOperationException | IOException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    static native long syscall6(long n, long a, long b, long c, long d, long e, long f);
    static byte getByte(long p) { return U.getByte(p); }
    static short getShort(long p) { return U.getShort(p); }
    static int getInt(long p) { return U.getInt(p); }
    static long getLong(long p) { return U.getLong(p); }
    static void putByte(long p, byte v) { U.putByte(p, v); }
    static void putShort(long p, short v) { U.putShort(p, v); }
    static void putInt(long p, int v) { U.putInt(p, v); }
    static void putLong(long p, long v) { U.putLong(p, v); }
    static int acquireInt(long p) { return U.getIntVolatile(null, p); }
    static void releaseInt(long p, int v) { U.putOrderedInt(null, p, v); }
    static void releaseShort(long p, short v) { U.storeFence(); U.putShort(p, v); }

    static void copyMemory(long src, long dst, int n) {
        if (n < 0) throw new IllegalArgumentException();
        if (src < dst && dst - src < n) {
            for (int i = n - 1; i >= 0; i--) U.putByte(dst + i, U.getByte(src + i));
        } else if (dst < src && src - dst < n) {
            for (int i = 0; i < n; i++) U.putByte(dst + i, U.getByte(src + i));
        } else U.copyMemory(src, dst, n);
    }
    static void copyToNative(byte[] src, int off, long dst, int n) {
        Objects.checkFromIndexSize(off, n, src.length);
        U.copyMemory(src, BASE + off, null, dst, n);
    }
    static void copyFromNative(long src, byte[] dst, int off, int n) {
        Objects.checkFromIndexSize(off, n, dst.length);
        U.copyMemory(null, src, dst, BASE + off, n);
    }
}
