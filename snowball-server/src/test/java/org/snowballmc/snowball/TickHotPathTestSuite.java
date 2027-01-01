package org.snowballmc.snowball;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.InsideBlockEffectType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.junit.jupiter.api.Test;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Suite
@SelectClasses(TickHotPathTest.class)
public class TickHotPathTestSuite {
}

class TickHotPathTest {
    private final List<String> events = new ArrayList<>();

    @Test
    void earlierInsertionAndSchedulingFromCallbackWakeTheQueue() {
        LevelTicks<String> ticks = new LevelTicks<>(key -> true);
        var chunk = new LevelChunkTicks<String>();
        chunk.schedule(new ScheduledTick<>("late", BlockPos.ZERO, 400, 0));
        ticks.addContainer(new ChunkPos(0, 0), chunk);
        ticks.tick(10, 8, (pos, type) -> events.add(type));
        ticks.schedule(new ScheduledTick<>("early", BlockPos.ZERO, 12, 1));
        ticks.tick(11, 8, (pos, type) -> events.add(type));
        assertEquals(List.of(), events);
        ticks.tick(12, 8, (pos, type) -> {
            events.add(type);
            ticks.schedule(new ScheduledTick<>("next", pos, 12, 2));
        });
        assertEquals(List.of("early"), events);
        ticks.tick(13, 8, (pos, type) -> events.add(type));
        ticks.tick(400, 8, (pos, type) -> events.add(type));
        assertEquals(List.of("early", "next", "late"), events);
    }

    @Test
    void pausedQueuesRecheckOnceAndKeepPriorityOnWake() {
        List<Long> checks = new ArrayList<>();
        AtomicBoolean ready = new AtomicBoolean();
        LevelTicks<String> ticks = new LevelTicks<>(key -> {
            checks.add(key);
            return ready.get();
        });
        for (int i = 0; i < 32; ++i) {
            ticks.addContainer(new ChunkPos(i, 0), new LevelChunkTicks<>());
            ticks.schedule(new ScheduledTick<>("t" + i, new BlockPos(i * 16, 0, 0), i < 2 ? 5 : 15,
                i == 1 ? TickPriority.HIGH : TickPriority.NORMAL, i));
        }
        ticks.tick(5, 1, (p, type) -> events.add(type));
        List<Long> order = List.copyOf(checks);
        assertEquals(2, order.size());
        checks.clear();
        ticks.tick(8, 1, (p, type) -> events.add(type));
        assertEquals(order, checks);
        checks.clear();
        ready.set(true);
        ticks.tick(9, 1, (p, type) -> events.add(type));
        assertEquals(order, checks);
        assertEquals(List.of("t1"), events);
        ticks.tick(10, 1, (p, type) -> events.add(type));
        assertEquals(List.of("t1", "t0"), events);
        ticks.tick(15, 32, (p, type) -> events.add(type));
        assertEquals(32, events.size());
    }

    @Test
    void pausedQueuesRespectRemovalsClockRewindsAndNewDeadlines() {
        AtomicBoolean ready = new AtomicBoolean();
        LevelTicks<String> ticks = new LevelTicks<>(key -> ready.get());
        for (int i = 0; i < 4; ++i) {
            ticks.addContainer(new ChunkPos(i, 0), new LevelChunkTicks<>());
            ticks.schedule(new ScheduledTick<>("t" + i, new BlockPos(i * 16, 0, 0), 4 + i, i));
        }
        ticks.tick(6, 8, (p, type) -> events.add(type));
        ticks.tick(5, 8, (p, type) -> events.add(type));
        ticks.removeContainer(new ChunkPos(0, 0));
        ticks.clearArea(new BoundingBox(new BlockPos(16, 0, 0)));
        ticks.schedule(new ScheduledTick<>("new", new BlockPos(48, 1, 0), 5, 9));
        ready.set(true);
        ticks.tick(5, 8, (p, type) -> events.add(type));
        assertEquals(List.of("new"), events);
        ticks.tick(7, 8, (p, type) -> events.add(type));
        assertEquals(List.of("new", "t2", "t3"), events);
    }

    @Test
    void retryPausedChunkAndBudgetOverflowWithoutReordering() {
        AtomicBoolean ready = new AtomicBoolean();
        LevelTicks<String> ticks = new LevelTicks<>(key -> ready.get());
        ticks.addContainer(new ChunkPos(0, 0), new LevelChunkTicks<>());
        ticks.addContainer(new ChunkPos(-1, 0), new LevelChunkTicks<>());
        ticks.schedule(new ScheduledTick<>("normal", BlockPos.ZERO, 7, 0));
        ticks.schedule(new ScheduledTick<>("high", new BlockPos(-1, 0, 0), 7, TickPriority.HIGH, 1));
        ticks.tick(7, 8, (pos, type) -> events.add(type));
        ready.set(true);
        ticks.tick(8, 0, (pos, type) -> events.add(type));
        assertEquals(List.of(), events);
        ticks.tick(9, 1, (pos, type) -> events.add(type));
        assertEquals(List.of("high"), events);
        ticks.tick(10, 1, (pos, type) -> events.add(type));
        assertEquals(List.of("high", "normal"), events);
    }

    @Test
    void removalClearAndReattachRespectRemainingDeadlines() {
        LevelTicks<String> ticks = new LevelTicks<>(key -> true);
        ChunkPos origin = new ChunkPos(0, 0);
        var chunk = new LevelChunkTicks<String>();
        ticks.addContainer(origin, chunk);
        ticks.schedule(new ScheduledTick<>("cleared", BlockPos.ZERO, 5, 0));
        ticks.schedule(new ScheduledTick<>("kept", new BlockPos(1, 0, 0), 90, 1));
        ticks.clearArea(new BoundingBox(BlockPos.ZERO));
        ticks.tick(5, 8, (pos, type) -> events.add(type));
        ticks.removeContainer(origin);
        ticks.tick(90, 8, (pos, type) -> events.add(type));
        assertEquals(List.of(), events);
        ticks.addContainer(origin, chunk);
        ticks.tick(91, 8, (pos, type) -> events.add(type));
        assertEquals(List.of("kept"), events);
    }

    @Test
    void singleChunkHonorsPauseBudgetPriorityAndDuplicateSuppression() {
        AtomicBoolean ready = new AtomicBoolean();
        LevelTicks<String> ticks = new LevelTicks<>(key -> ready.get());
        BlockPos pos = new BlockPos(-16, 0, 0);
        ticks.addContainer(new ChunkPos(-1, 0), new LevelChunkTicks<>());
        ticks.schedule(new ScheduledTick<>("normal", pos, 5, 1));
        ticks.schedule(new ScheduledTick<>("high", pos, 5, TickPriority.HIGH, 2));
        ticks.schedule(new ScheduledTick<>("normal", pos, 2, 3));
        ticks.schedule(new ScheduledTick<>("later", pos, 7, 4));
        ticks.tick(5, 2, (p, type) -> events.add(type));
        ready.set(true);
        ticks.tick(5, 0, (p, type) -> events.add(type));
        assertEquals(List.of(), events);
        ticks.tick(5, 1, (p, type) -> events.add(type));
        assertEquals(List.of("high"), events);
        ticks.tick(6, 8, (p, type) -> events.add(type));
        assertEquals(List.of("high", "normal"), events);
        ticks.tick(7, 8, (p, type) -> events.add(type));
        assertEquals(List.of("high", "normal", "later"), events);
    }

    @Test
    void staleFirstChunkDoesNotHideSecondOrReplacement() {
        LevelTicks<String> ticks = new LevelTicks<>(key -> true);
        ChunkPos origin = new ChunkPos(0, 0);
        ticks.addContainer(origin, new LevelChunkTicks<>());
        ticks.addContainer(new ChunkPos(1, 0), new LevelChunkTicks<>());
        ticks.schedule(new ScheduledTick<>("other", new BlockPos(16, 0, 0), 12, 1));
        ticks.schedule(new ScheduledTick<>("removed", BlockPos.ZERO, 2, 2));
        ticks.removeContainer(origin);
        ticks.addContainer(origin, new LevelChunkTicks<>());
        ticks.schedule(new ScheduledTick<>("replacement", BlockPos.ZERO, 15, 3));
        ticks.tick(2, 8, (p, type) -> events.add(type));
        assertEquals(List.of(), events);
        ticks.tick(12, 8, (p, type) -> events.add(type));
        ticks.tick(15, 8, (p, type) -> events.add(type));
        assertEquals(List.of("other", "replacement"), events);
    }

    @Test
    void callbackCanInspectAndClearTheCollectedBatch() {
        LevelTicks<String> ticks = new LevelTicks<>(key -> true);
        ticks.addContainer(new ChunkPos(0, 0), new LevelChunkTicks<>());
        BlockPos second = new BlockPos(1, 0, 0);
        ticks.schedule(new ScheduledTick<>("first", BlockPos.ZERO, 1, 0));
        ticks.schedule(new ScheduledTick<>("second", second, 1, 1));
        ticks.tick(1, 2, (pos, type) -> {
            events.add(type);
            assertEquals(true, ticks.willTickThisTick(second, "second"));
            ticks.clearArea(new BoundingBox(second));
            ticks.schedule(new ScheduledTick<>("again", pos, 1, 2));
        });
        ticks.tick(2, 2, (pos, type) -> events.add(type));
        assertEquals(List.of("first", "again"), events);
    }

    @Test
    void callbacksSurviveEmptyStepsAndRetainOrderAndPosition() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        Entity entity = mock(Entity.class);
        when(entity.isAlive()).thenReturn(true);
        var collector = new InsideBlockEffectApplier.StepBasedCollector();
        var pos = new BlockPos.MutableBlockPos(1, 2, 3);
        collector.advanceStep(0, pos);
        collector.runAfter(InsideBlockEffectType.EXTINGUISH, e -> events.add("last"));
        collector.runBefore(InsideBlockEffectType.FREEZE, e -> events.add("first"));
        collector.advanceStep(1, pos);
        collector.advanceStep(2, pos);
        collector.apply(InsideBlockEffectType.LAVA_IGNITE);
        pos.set(2, 3, 4);
        collector.apply(InsideBlockEffectType.LAVA_IGNITE);
        pos.set(3, 4, 5);
        collector.advanceStep(3, pos);
        collector.applyAndClear(entity);
        verify(entity).lavaIgnite(new BlockPos(2, 3, 4));
        collector.advanceStep(0, pos);
        collector.runAfter(InsideBlockEffectType.FREEZE, e -> events.add("after"));
        collector.applyAndClear(entity);
        collector.runBefore(InsideBlockEffectType.FREEZE, e -> events.add("before"));
        collector.applyAndClear(entity);
        collector.applyAndClear(entity);
        assertEquals(List.of("first", "last", "after", "before"), events);
    }

    @Test
    void derivedIdentifiersHaveIndependentText() {
        Identifier id = Identifier.parse("snowball:tick");
        assertEquals("snowball:tick", id.toString());
        assertEquals("snowball:tick_2", id.withSuffix("_2").toString());
        assertEquals("snowball:tick", id.toString());
        assertEquals("minecraft:tick", Identifier.parse("tick").toString());
    }
}
