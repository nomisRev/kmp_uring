package uring.http.fuzz;

import com.code_intelligence.jazzer.api.HookType;
import com.code_intelligence.jazzer.api.MethodHook;
import java.lang.invoke.MethodHandle;

/**
 * Bounds for the reads of native memory, all of which go through uring's Platform functions. While a target has entered
 * them for a parser's input, these hooks check each read its thread makes, so that a read past the input fails where it
 * happens. Jazzer loads hooks with the boot class loader, and the jar they come from with them: this class uses only the
 * JDK, and has a jar of its own.
 */
public final class MemoryHooks {
    private static final String PLATFORM = "uring.Platform_jvmKt";
    private static Thread owner;
    private static long from;
    private static long until;

    private MemoryHooks() {}

    public static void enter(long address, int length) {
        owner = Thread.currentThread();
        from = address;
        until = address + length;
    }

    public static void exit() {
        owner = null;
    }

    private static void check(long address, long size) {
        if (owner != Thread.currentThread() || size <= 0) return;
        if (address < from || address + size > until) {
            throw new AssertionError("a read of " + size + " bytes at " + (address - from) + ", outside the "
                + (until - from) + " of the input");
        }
    }

    @MethodHook(type = HookType.BEFORE, targetClassName = PLATFORM, targetMethod = "getByte")
    public static void getByte(MethodHandle method, Object self, Object[] arguments, int hookId) {
        check((long) arguments[0], 1);
    }

    @MethodHook(type = HookType.BEFORE, targetClassName = PLATFORM, targetMethod = "getShort")
    public static void getShort(MethodHandle method, Object self, Object[] arguments, int hookId) {
        check((long) arguments[0], 2);
    }

    @MethodHook(type = HookType.BEFORE, targetClassName = PLATFORM, targetMethod = "getInt")
    public static void getInt(MethodHandle method, Object self, Object[] arguments, int hookId) {
        check((long) arguments[0], 4);
    }

    @MethodHook(type = HookType.BEFORE, targetClassName = PLATFORM, targetMethod = "getLong")
    public static void getLong(MethodHandle method, Object self, Object[] arguments, int hookId) {
        check((long) arguments[0], 8);
    }

    // copyFromNative(src, dst, dstOffset, length)
    @MethodHook(type = HookType.BEFORE, targetClassName = PLATFORM, targetMethod = "copyFromNative")
    public static void copyFromNative(MethodHandle method, Object self, Object[] arguments, int hookId) {
        check((long) arguments[0], (int) arguments[3]);
    }

    // copyMemory(src, dst, length)
    @MethodHook(type = HookType.BEFORE, targetClassName = PLATFORM, targetMethod = "copyMemory")
    public static void copyMemory(MethodHandle method, Object self, Object[] arguments, int hookId) {
        check((long) arguments[0], (int) arguments[2]);
    }
}
