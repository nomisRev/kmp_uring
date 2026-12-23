package uring;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * Checked native memory, for the checks: with {@code -During.checkMemory=true} each read, write and copy of native
 * memory, and each range handed to the kernel or OpenSSL, must lie within one open region.
 *
 * <p>Memory is open from its allocation to its free, a receive buffer from the completion that fills it to its
 * recycle, for the bytes received only, and memory OpenSSL lends while the code reads it. Allocations lie between
 * guards that nothing maps, and freed ones keep their addresses for a while, without their pages: an access past an
 * end, or through a pointer kept past a free, finds no open memory. What a send reads is pinned until its completion,
 * and may then be neither written nor freed.
 *
 * <p>A violation prints what it found to the process's standard error and halts the process with status 66, since a
 * handler, or OpenSSL around a callback, could otherwise catch it.
 */
final class MemoryCheck {
    static final boolean ON = Boolean.getBoolean("uring.checkMemory");

    private MemoryCheck() {}

    private static final class Region {
        final long start;
        final long end;
        final String what;
        volatile boolean open = true;
        volatile int pins;
        String closedAs;

        Region(long start, long end, String what) {
            this.start = start;
            this.end = end;
            this.what = what;
        }

        @Override
        public String toString() {
            return what + " [" + hex(start) + ", " + hex(end) + "), " + (end - start) + " bytes";
        }
    }

    // Open regions by their start, which never overlap; changed under the class's lock, read without it.
    private static final ConcurrentSkipListMap<Long, Region> OPEN = new ConcurrentSkipListMap<>();
    // Allocations by their start: their sizes, so that a free must give the same.
    private static final Map<Long, Long> ALLOCATIONS = new java.util.HashMap<>();
    // Ranges that sends read: address to length, a list per start, since two sends may start at one address.
    private static final Map<Long, ArrayDeque<Long>> PINS = new java.util.HashMap<>();
    // The last regions closed, for the report.
    private static final Region[] CLOSED = new Region[4096];
    private static int closedNext;
    // Freed allocations whose addresses are still taken, oldest first: base and size, two longs each.
    private static final ArrayDeque<long[]> QUARANTINE = new ArrayDeque<>();
    private static final int QUARANTINED = 4096;

    private static final ThreadLocal<Region[]> LAST = ThreadLocal.withInitial(() -> new Region[1]);
    private static final PrintStream ERR = new PrintStream(new FileOutputStream(FileDescriptor.err), true);

    static synchronized void allocated(long address, long size) {
        ALLOCATIONS.put(address, size);
        open(address, size, "allocated memory");
    }

    static synchronized void freed(long address, long size) {
        Long allocated = ALLOCATIONS.get(address);
        if (allocated == null || allocated != size) {
            fail("a free of " + size + " bytes at " + hex(address) + ", "
                + (allocated == null ? "which is no allocation: " + describe(address, 1) : "an allocation of " + allocated));
        }
        close(address, size, "freed");
        ALLOCATIONS.remove(address);
    }

    static synchronized void opened(long address, long size, String what) {
        open(address, size, what);
    }

    static synchronized void closed(long address, long size, String how) {
        close(address, size, how);
    }

    /** Keeps the addresses of a freed allocation for a while: the one it gives up, if any, is for the caller to unmap. */
    static synchronized long[] quarantine(long base, long size) {
        QUARANTINE.addLast(new long[] {base, size});
        return QUARANTINE.size() > QUARANTINED ? QUARANTINE.removeFirst() : null;
    }

    static synchronized void pin(long address, long size) {
        if (size <= 0) return;
        check(address, size, false);
        PINS.computeIfAbsent(address, a -> new ArrayDeque<>()).addLast(size);
        OPEN.floorEntry(address).getValue().pins++;
    }

    static synchronized void unpin(long address, long size) {
        if (size <= 0) return;
        ArrayDeque<Long> sizes = PINS.get(address);
        if (sizes == null || !sizes.remove(size)) fail("an unpin of " + size + " bytes at " + hex(address) + ", not pinned");
        if (sizes.isEmpty()) PINS.remove(address);
        Map.Entry<Long, Region> entry = OPEN.floorEntry(address);
        if (entry == null || entry.getValue().end < address + size) {
            fail("the send of " + size + " bytes at " + hex(address) + " completed after its memory was closed");
        }
        entry.getValue().pins--;
    }

    static void read(long address, long size) {
        if (size > 0) check(address, size, false);
    }

    static void write(long address, long size) {
        if (size > 0) check(address, size, true);
    }

    private static void check(long address, long size, boolean write) {
        Region[] last = LAST.get();
        Region region = last[0];
        if (region == null || !region.open || address < region.start || address + size > region.end) {
            Map.Entry<Long, Region> entry = OPEN.floorEntry(address);
            region = entry == null ? null : entry.getValue();
            if (region == null || !region.open || address + size > region.end || address + size < address) {
                fail("a " + (write ? "write" : "read") + " of " + size + (size == 1 ? " byte at " : " bytes at ") + hex(address) + ": "
                    + describe(address, size));
            }
            last[0] = region;
        }
        if (write && region.pins != 0) checkPins(address, size);
    }

    private static synchronized void checkPins(long address, long size) {
        for (Map.Entry<Long, ArrayDeque<Long>> pin : PINS.entrySet()) {
            for (long length : pin.getValue()) {
                if (address < pin.getKey() + length && pin.getKey() < address + size) {
                    fail("a write of " + size + (size == 1 ? " byte at " : " bytes at ") + hex(address) + ", into the " + length + " bytes at "
                        + hex(pin.getKey()) + " that a send reads");
                }
            }
        }
    }

    // Under the lock.
    private static void open(long address, long size, String what) {
        if (size <= 0) return;
        Map.Entry<Long, Region> below = OPEN.floorEntry(address + size - 1);
        if (below != null && below.getValue().end > address) {
            fail("opens " + size + " bytes at " + hex(address) + " as " + what + ", within " + below.getValue());
        }
        OPEN.put(address, new Region(address, address + size, what));
    }

    // Under the lock: what is open within the range closes, and what straddles one of its ends may not.
    private static void close(long address, long size, String how) {
        if (size <= 0) return;
        long end = address + size;
        Map.Entry<Long, Region> below = OPEN.lowerEntry(address);
        if (below != null && below.getValue().end > address) {
            fail("closes " + size + " bytes at " + hex(address) + " (" + how + "), within " + below.getValue());
        }
        for (Region region : OPEN.subMap(address, end).values().toArray(new Region[0])) {
            if (region.end > end) fail("closes " + size + " bytes at " + hex(address) + " (" + how + "), across " + region);
            if (region.pins != 0) fail(how + ": " + region + ", which a send still reads");
            region.open = false;
            region.closedAs = how;
            OPEN.remove(region.start);
            CLOSED[closedNext] = region;
            closedNext = (closedNext + 1) % CLOSED.length;
        }
    }

    private static String describe(long address, long size) {
        Map.Entry<Long, Region> entry = OPEN.floorEntry(address);
        if (entry != null && entry.getValue().end > address) {
            Region region = entry.getValue();
            return (address + size - region.end) + " bytes past the end of " + region;
        }
        StringBuilder found = new StringBuilder();
        synchronized (MemoryCheck.class) {
            for (int i = 1; i <= CLOSED.length; i++) {
                Region region = CLOSED[Math.floorMod(closedNext - i, CLOSED.length)];
                if (region != null && region.start <= address && address < region.end) {
                    found.append("in ").append(region).append(", closed: ").append(region.closedAs);
                    break;
                }
            }
        }
        if (found.length() == 0) found.append("in no memory the code has");
        Map.Entry<Long, Region> after = OPEN.higherEntry(address);
        if (entry != null) found.append("; ").append(address - entry.getValue().end).append(" bytes after ").append(entry.getValue());
        if (after != null) found.append("; ").append(after.getKey() - address).append(" bytes before ").append(after.getValue());
        return found.toString();
    }

    private static void fail(String what) {
        synchronized (ERR) {
            ERR.println("uring memory check: " + what + ", on " + Thread.currentThread().getName());
            new Throwable("here").printStackTrace(ERR);
            ERR.flush();
        }
        Runtime.getRuntime().halt(66);
    }

    private static String hex(long address) {
        return "0x" + Long.toHexString(address);
    }
}
