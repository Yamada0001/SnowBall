package org.snowballmc.snowball;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.IntConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;

/** Manual comparison on the server test runtime classpath. No timing assertions in CI. */
public final class TickBenchmark {
    private static final com.sun.management.ThreadMXBean MEMORY =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static volatile Object sink;
    private static final int WARMUP = 5;
    private static final int ROUNDS = 9;
    private static volatile long clock;
    private static int fired;

    public static void main(String[] args) {
        for (int count : new int[] {1, 64, 1024, 4096}) {
            LevelTicks<String> ticks = new LevelTicks<>(key -> true);
            for (int i = 0; i < count; i++) {
                ticks.addContainer(new ChunkPos(i, 0), new LevelChunkTicks<>());
                ticks.schedule(new ScheduledTick<>("future", new BlockPos(i * 16, 0, 0), Long.MAX_VALUE, i));
            }
            measure("future/" + count, Math.max(4000, 2000000 / count),
                i -> {
                    ticks.tick(clock + i, 65536, (pos, type) -> fired++);
                    sink = ticks;
                });
            if (fired != 0) throw new AssertionError("Early tick");
            ticks.tick(Long.MAX_VALUE, 65536, (pos, type) -> fired++);
            if (fired != count) throw new AssertionError("Missing tick");
            fired = 0;
        }
        LevelTicks<String> busy = new LevelTicks<>(key -> true);
        busy.addContainer(new ChunkPos(0, 0), new LevelChunkTicks<>());
        measure("due/1", 100000, i -> {
            busy.schedule(new ScheduledTick<>("now", BlockPos.ZERO, i, i));
            busy.tick(i, 65536, (pos, type) -> fired++);
        });
        if (fired != (WARMUP + ROUNDS) * 100000) throw new AssertionError("Busy tick count: " + fired);
        LevelTicks<String> sparse = new LevelTicks<>(key -> true);
        for (int i = 0; i < 4096; i++) {
            sparse.addContainer(new ChunkPos(i, 0), new LevelChunkTicks<>());
            sparse.schedule(new ScheduledTick<>("later", new BlockPos(i * 16, 0, 0), Long.MAX_VALUE, i));
        }
        fired = 0;
        measure("due/1-of-4096", 4000, i -> {
            sparse.schedule(new ScheduledTick<>("now", new BlockPos((i & 4095) * 16, 0, 0), i, i));
            sparse.tick(i, 65536, (pos, type) -> fired++);
        });
        if (fired != (WARMUP + ROUNDS) * 4000 || sparse.count() != 4096) throw new AssertionError("Sparse tick count");
        // Two loaded, non-ticking chunks must be retried, without running the other chunks early.
        for (int size : new int[] {64, 4096, 16384}) {
            boolean[] ready = {false};
            LevelTicks<String> paused = new LevelTicks<>(key -> ready[0]);
            for (int i = 0; i < size; ++i) {
                paused.addContainer(new ChunkPos(i, 0), new LevelChunkTicks<>());
                paused.schedule(new ScheduledTick<>("paused", new BlockPos(i * 16, 0, 0), i < 2 ? 0 : 1_000_000, i));
            }
            fired = 0;
            measure("blocked/2-of-" + size, Math.max(500, 2000000 / size), i -> {
                paused.tick(i, 65536, (pos, type) -> fired++);
                sink = paused;
            });
            if (fired != 0) throw new AssertionError("Paused chunk ticked early");
            ready[0] = true;
            paused.tick(999999, 65536, (pos, type) -> fired++);
            if (fired != 2 || paused.count() != size - 2) throw new AssertionError("Missed wake-up");
        }
        for (int size : new int[] {1024, 4096, 16384}) {
            boolean[] ready = {false};
            LevelTicks<String> paused = new LevelTicks<>(key -> ready[0]);
            for (int i = 0; i < size; ++i) {
                paused.addContainer(new ChunkPos(i, 0), new LevelChunkTicks<>());
                paused.schedule(new ScheduledTick<>("paused", new BlockPos(i * 16, 0, 0), i < 32 ? 0 : 1_000_000, i));
            }
            fired = 0;
            measure("blocked/32-of-" + size, Math.max(500, 2000000 / size), i -> {
                paused.tick(i, 65536, (pos, type) -> fired++);
                sink = paused;
            });
            if (fired != 0) throw new AssertionError("Paused chunk ticked early");
            ready[0] = true;
            paused.tick(999999, 65536, (pos, type) -> fired++);
            if (fired != 32 || paused.count() != size - 32) throw new AssertionError("Missed wake-up");
        }
        var collector = new InsideBlockEffectApplier.StepBasedCollector();
        measure("empty-contact", 300000, i -> {
            collector.advanceStep(i, BlockPos.ZERO);
            sink = collector;
            collector.applyAndClear(null); // An empty step must not access an entity.
        });
        sink = collector;
        Identifier[] ids = new Identifier[256];
        for (int i = 0; i < ids.length; i++) ids[i] = Identifier.withDefaultNamespace("test_" + i);
        measure("identifier", 500000, i -> sink = ids[i & 255].toString());
    }

    private static void measure(String name, int operations, IntConsumer task) {
        long thread = Thread.currentThread().threadId();
        long[] nanos = new long[ROUNDS];
        long[] bytes = new long[ROUNDS];
        for (int round = -WARMUP; round < nanos.length; round++) {
            long before = MEMORY.getThreadAllocatedBytes(thread);
            long start = System.nanoTime();
            for (int i = 0; i < operations; i++) task.accept(i);
            long elapsed = System.nanoTime() - start;
            long allocated = MEMORY.getThreadAllocatedBytes(thread) - before;
            if (round >= 0) {
                nanos[round] = elapsed;
                bytes[round] = allocated;
            }
        }
        Arrays.sort(nanos);
        Arrays.sort(bytes);
        System.out.printf(Locale.ROOT, "%s %.2f ns/op %.2f B/op%n", name,
            (double) nanos[4] / operations, (double) bytes[4] / operations);
    }
}
