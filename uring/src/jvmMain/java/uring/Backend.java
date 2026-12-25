package uring;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import static java.lang.foreign.ValueLayout.*;

final class Backend {
    private static final Linker LINKER = Linker.nativeLinker();
    private static final StructLayout STATE = Linker.Option.captureStateLayout();
    private static final long ERRNO = STATE.byteOffset(MemoryLayout.PathElement.groupElement("errno"));
    private static final ThreadLocal<MemorySegment> CALL_STATE =
        ThreadLocal.withInitial(() -> Arena.ofAuto().allocate(STATE));
    private static final MethodHandle SYSCALL = LINKER.downcallHandle(
        LINKER.defaultLookup().find("syscall").orElseThrow(),
        FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG),
        Linker.Option.firstVariadicArg(1), Linker.Option.captureCallState("errno"));

    static long syscall6(long n, long a, long b, long c, long d, long e, long f) throws Throwable {
        var state = CALL_STATE.get();
        long rc = (long) SYSCALL.invokeExact(state, n, a, b, c, d, e, f);
        return rc == -1 ? -state.get(JAVA_INT, ERRNO) : rc;
    }

    private static final MemorySegment ALL = MemorySegment.NULL.reinterpret(Long.MAX_VALUE);
    private static final VarHandle INT = JAVA_INT.varHandle();
    private static final VarHandle SHORT = JAVA_SHORT.varHandle();

    // MemoryCheck.ON is a constant: without -During.checkMemory=true the JIT drops the checks.
    static byte getByte(long p) {
        if (MemoryCheck.ON) MemoryCheck.read(p, 1);
        return ALL.get(JAVA_BYTE, p);
    }
    static short getShort(long p) {
        if (MemoryCheck.ON) MemoryCheck.read(p, 2);
        return ALL.get(JAVA_SHORT_UNALIGNED, p);
    }
    static int getInt(long p) {
        if (MemoryCheck.ON) MemoryCheck.read(p, 4);
        return ALL.get(JAVA_INT_UNALIGNED, p);
    }
    static long getLong(long p) {
        if (MemoryCheck.ON) MemoryCheck.read(p, 8);
        return ALL.get(JAVA_LONG_UNALIGNED, p);
    }
    static void putByte(long p, byte v) {
        if (MemoryCheck.ON) MemoryCheck.write(p, 1);
        ALL.set(JAVA_BYTE, p, v);
    }
    static void putShort(long p, short v) {
        if (MemoryCheck.ON) MemoryCheck.write(p, 2);
        ALL.set(JAVA_SHORT_UNALIGNED, p, v);
    }
    static void putInt(long p, int v) {
        if (MemoryCheck.ON) MemoryCheck.write(p, 4);
        ALL.set(JAVA_INT_UNALIGNED, p, v);
    }
    static void putLong(long p, long v) {
        if (MemoryCheck.ON) MemoryCheck.write(p, 8);
        ALL.set(JAVA_LONG_UNALIGNED, p, v);
    }
    static int acquireInt(long p) {
        if (MemoryCheck.ON) MemoryCheck.read(p, 4);
        return (int) INT.getAcquire(ALL, p);
    }
    static void releaseInt(long p, int v) {
        if (MemoryCheck.ON) MemoryCheck.write(p, 4);
        INT.setRelease(ALL, p, v);
    }
    static void releaseShort(long p, short v) {
        if (MemoryCheck.ON) MemoryCheck.write(p, 2);
        SHORT.setRelease(ALL, p, v);
    }

    static void copyMemory(long src, long dst, int n) {
        if (MemoryCheck.ON) {
            MemoryCheck.read(src, n);
            MemoryCheck.write(dst, n);
        }
        MemorySegment.copy(ALL, src, ALL, dst, n);
    }
    static void copyToNative(byte[] src, int off, long dst, int n) {
        if (MemoryCheck.ON) MemoryCheck.write(dst, n);
        MemorySegment.copy(src, off, ALL, JAVA_BYTE, dst, n);
    }
    static void copyFromNative(long src, byte[] dst, int off, int n) {
        if (MemoryCheck.ON) MemoryCheck.read(src, n);
        MemorySegment.copy(ALL, JAVA_BYTE, src, dst, off, n);
    }
}
