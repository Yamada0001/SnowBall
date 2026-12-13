package org.snowballmc.snowball;

import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.VarInt;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;

public final class ServerHotPathsBenchmark {
    private static volatile Object sink;
    private static volatile int checksum;
    private static int ticks;

    public static void main(String[] args) {
        GoalSelector goals = new GoalSelector();
        for (int i = 0; i < 12; i++) {
            Goal goal = new Goal() {
                public boolean canUse() { return true; }
                public void tick() { ticks++; }
            };
            goal.setFlags(EnumSet.of(Goal.Flag.values()[i % 4]));
            goals.addGoal(i, goal);
        }
        measure("goal-12", i -> goals.tick());
        if (ticks != 4 * 14 * 100000) throw new AssertionError(ticks);
        var pos = new ChunkPos(0, 0);
        List<SavedTick<String>> empty = List.of();
        measure("chunk-empty", i -> sink = SavedTick.filterTickListForChunk(empty, pos));
        var entries = new ArrayList<SavedTick<String>>();
        for (int i = 0; i < 64; i++) entries.add(new SavedTick<>("water", new BlockPos(i & 15, 10, i >> 4), i, TickPriority.NORMAL));
        var saved = List.copyOf(entries);
        measure("chunk-64", i -> sink = SavedTick.filterTickListForChunk(saved, pos));
        var out = Unpooled.directBuffer(16);
        try {
            measure("varint-long", i -> {
                VarInt.write(out.clear(), i * 16777619);
                checksum = out.writerIndex() + out.getByte(0);
            });
            measure("varint-short", i -> {
                VarInt.write(out.clear(), i & 16383);
                checksum = out.writerIndex() + out.getByte(0);
            });
        } finally { out.release(); }
    }

    private static void measure(String name, IntConsumer task) {
        long[] times = new long[9];
        for (int round = -5; round < times.length; round++) {
            long start = System.nanoTime();
            for (int i = 0; i < 100000; i++) task.accept(i);
            long elapsed = System.nanoTime() - start;
            if (round >= 0) times[round] = elapsed;
        }
        Arrays.sort(times);
        System.out.printf(Locale.ROOT, "%s %.2f ns/op%n", name, times[4] / 100000.0);
    }
}
