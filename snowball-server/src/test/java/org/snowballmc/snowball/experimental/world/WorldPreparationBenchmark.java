package org.snowballmc.snowball.experimental.world;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;

/** Times preparation, barrier and commit together, not just the work inside the pool. */
public final class WorldPreparationBenchmark {
    private static final int WORLDS = 4;
    private static final int ACTIVE = 16;
    private static final int STEPS = 100;
    private static int fired;

    public static void main(String[] args) {
        for (int size : new int[] {1024, 4096, 16384}) {
            var queues = new ArrayList<LevelTicks<String>>();
            for (int w = 0; w < WORLDS; ++w) {
                var ticks = new LevelTicks<String>(key -> true);
                for (int i = 0; i < size; ++i) {
                    ticks.addContainer(new ChunkPos(i, w), new LevelChunkTicks<>());
                    ticks.schedule(new ScheduledTick<>("future", new BlockPos(i * 16, 0, w * 16), Long.MAX_VALUE, i));
                }
                queues.add(ticks);
            }
            long[][] times = new long[3][9];
            try (var pool = new ParallelWorldTicker<LevelTicks<String>>(WORLDS, Thread::new)) {
                for (int round = -5; round < times[0].length; ++round) {
                    for (int pass = 0; pass < 3; ++pass) {
                        int mode = Math.floorMod(round + pass, 3);
                        long elapsed = run(queues, pool, size, mode);
                        if (round >= 0) times[mode][round] = elapsed;
                    }
                }
            }
            for (var queue : queues) if (queue.count() != size) throw new AssertionError("lost future ticks");
            Arrays.sort(times[0]);
            Arrays.sort(times[1]);
            Arrays.sort(times[2]);
            System.out.printf(Locale.ROOT, "4 worlds x %d: serial %.2f us, %s %.2f us (%.2fx), cooperative %.2f us (%.2fx vs serial, %.2fx vs previous)%n", size,
                times[0][4] / 1000.0 / STEPS, size < 4096 ? "serial fallback" : "parallel", times[1][4] / 1000.0 / STEPS, (double) times[0][4] / times[1][4],
                times[2][4] / 1000.0 / STEPS, (double) times[0][4] / times[2][4], (double) times[1][4] / times[2][4]);
        }
    }

    private static long run(List<LevelTicks<String>> queues, ParallelWorldTicker<LevelTicks<String>> pool, int size, int mode) {
        fired = 0;
        long start = System.nanoTime();
        for (int tick = 0; tick < STEPS; ++tick) {
            for (int w = 0; w < WORLDS; ++w) {
                for (int i = 0; i < ACTIVE; ++i) {
                    queues.get(w).schedule(new ScheduledTick<>("due", new BlockPos(i * 16, 0, w * 16), tick, i));
                }
            }
            final int now = tick;
            if (mode == 2) {
                AsyncWorldTicker.tick(pool, queues, queue -> {
                    if (queue.snowball$needsPreparation(now)) queue.snowball$prepare(now);
                    AsyncWorldTicker.onCoordinator(queue, () -> commit(queue, now));
                });
                continue;
            }
            if (mode == 1) {
                List<LevelTicks<String>> jobs = null;
                for (var queue : queues) {
                    if (queue.snowball$needsPreparation(now)) {
                        if (jobs == null) jobs = new ArrayList<>();
                        jobs.add(queue);
                    }
                }
                if ((jobs == null ? 0 : jobs.size()) != (size < 4096 ? 0 : WORLDS)) throw new AssertionError("admission");
                if (jobs != null && jobs.size() > 1) pool.tickBatches(jobs, queue -> queue.snowball$prepare(now));
            }
            for (var queue : queues) commit(queue, now);
        }
        long nanos = System.nanoTime() - start;
        if (fired != WORLDS * ACTIVE * STEPS) throw new AssertionError("missed or duplicate callback");
        return nanos;
    }

    private static void commit(LevelTicks<String> queue, int now) {
        queue.tick(now, ACTIVE, (pos, type) -> {
            if (!"due".equals(type)) throw new AssertionError("early future tick");
            fired++;
        });
    }
}
