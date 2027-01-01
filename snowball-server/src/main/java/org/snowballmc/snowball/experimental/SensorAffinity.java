package org.snowballmc.snowball.experimental;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.platform.unix.LibCAPI.size_t;
import com.sun.jna.platform.win32.BaseTSD.ULONG_PTR;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinNT.GROUP_AFFINITY;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.win32.StdCallLibrary;
import org.snowballmc.snowball.LeavesLogger;

import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

/** Optional, thread-local CPU restriction. Call once from the dedicated sensor worker, never its creator. */
public final class SensorAffinity {
    static final int CPU_LIMIT = 1024; // Linux cpu_set_t; Windows is further limited to one processor group.

    private SensorAffinity() {}

    public static void bindCurrentThread(List<Integer> cores) {
        if (cores.isEmpty()) return;
        try {
            BitSet original = currentMask();
            BitSet requested = new BitSet();
            for (int core : cores) {
                if (core < 0 || core >= CPU_LIMIT || !original.get(core)) {
                    throw new IllegalArgumentException("CPU " + core + " is outside the worker's allowed mask " + original);
                }
                requested.set(core);
            }
            if (!original.equals(requested)) {
                setMask(requested);
                try {
                    // Linux may silently intersect the request with a cpuset. Never report a partial bind as success.
                    if (!currentMask().equals(requested)) throw new IllegalStateException("CPU mask did not match after binding");
                } catch (RuntimeException | LinkageError failure) {
                    setMask(original);
                    throw failure;
                }
            }
            LeavesLogger.LOGGER.info("Sensor worker {} verified CPU affinity {}", Thread.currentThread().getName(), requested);
        } catch (RuntimeException | LinkageError failure) {
            LeavesLogger.LOGGER.warn("Sensor worker {} could not verify CPU affinity {}; continuing without guaranteed binding: {}",
                Thread.currentThread().getName(), cores, failure.toString());
        }
    }

    static BitSet currentMask() {
        if (Thread.currentThread().isVirtual()) throw new UnsupportedOperationException("cannot bind a shared carrier thread");
        if (Platform.isLinux() && Native.LONG_SIZE == Long.BYTES) {
            long[] words = new long[CPU_LIMIT / Long.SIZE];
            if (Linux.INSTANCE.sched_getaffinity(0, new size_t(words.length * Long.BYTES), words) != 0) {
                throw nativeFailure("sched_getaffinity");
            }
            return BitSet.valueOf(words);
        }
        if (Platform.isWindows()) {
            if (Windows.INSTANCE.GetActiveProcessorGroupCount() != 1) {
                throw new UnsupportedOperationException("multiple Windows processor groups");
            }
            GROUP_AFFINITY group = new GROUP_AFFINITY();
            if (!Windows.INSTANCE.GetThreadGroupAffinity(Kernel32.INSTANCE.GetCurrentThread(), group)) {
                throw nativeFailure("GetThreadGroupAffinity");
            }
            return BitSet.valueOf(new long[]{group.mask.longValue()});
        }
        throw new UnsupportedOperationException("sensor affinity requires 64-bit Linux or single-group Windows");
    }

    private static void setMask(BitSet mask) {
        if (Platform.isLinux()) {
            long[] words = Arrays.copyOf(mask.toLongArray(), CPU_LIMIT / Long.SIZE);
            if (Linux.INSTANCE.sched_setaffinity(0, new size_t(words.length * Long.BYTES), words) != 0) {
                throw nativeFailure("sched_setaffinity");
            }
        } else {
            ULONG_PTR bits = new ULONG_PTR(mask.toLongArray()[0]);
            if (Windows.INSTANCE.SetThreadAffinityMask(Kernel32.INSTANCE.GetCurrentThread(), bits).longValue() == 0) {
                throw nativeFailure("SetThreadAffinityMask");
            }
        }
    }

    private static IllegalStateException nativeFailure(String operation) {
        return new IllegalStateException(operation + " failed with OS error " + Native.getLastError());
    }

    // JNA maps caller-owned arrays/structures and pointer-width types. No raw pointers, process-wide setters or JNI code.
    private interface Linux extends Library {
        Linux INSTANCE = Native.load(Platform.C_LIBRARY_NAME, Linux.class);
        int sched_getaffinity(int pid, size_t size, long[] mask);
        int sched_setaffinity(int pid, size_t size, long[] mask);
    }

    private interface Windows extends StdCallLibrary {
        Windows INSTANCE = Native.load("kernel32", Windows.class);
        short GetActiveProcessorGroupCount();
        boolean GetThreadGroupAffinity(HANDLE thread, GROUP_AFFINITY affinity);
        ULONG_PTR SetThreadAffinityMask(HANDLE thread, ULONG_PTR mask);
    }
}
