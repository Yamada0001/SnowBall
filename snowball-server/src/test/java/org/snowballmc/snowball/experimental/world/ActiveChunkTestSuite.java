package org.snowballmc.snowball.experimental.world;

import ca.spottedleaf.concurrentutil.executor.queue.PrioritisedTaskQueue;
import ca.spottedleaf.concurrentutil.lock.ReentrantAreaLock;
import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.util.SimpleThreadUnsafeRandom;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup;
import ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import io.papermc.paper.configuration.WorldConfiguration;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.gamerules.GameRules;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.snowballmc.snowball.util.NaturalSpawnCountPipeline;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(30)
class ActiveChunkTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void fullTickKeepsSpawningAndRandomTicksLocalButPumpsGlobalTasksOnCoordinator() throws Exception {
        var primary = Thread.currentThread();
        var level = mock(ServerLevel.class);
        var server = mock(MinecraftServer.class);
        var loader = mock(RegionizedPlayerChunkLoader.class);
        var rate = mock(net.minecraft.server.ServerTickRateManager.class);
        var rules = mock(GameRules.class);
        var config = mock(WorldConfiguration.class);
        config.unsupportedSettings = config.new UnsupportedSettings();
        config.unsupportedSettings.ticking = config.unsupportedSettings.new Ticking();
        config.entities = mock(WorldConfiguration.Entities.class);
        config.entities.spawning = mock(WorldConfiguration.Entities.Spawning.class);
        when(level.paperConfig()).thenReturn(config);
        when(level.tickRateManager()).thenReturn(rate);
        when(rate.runsNormally()).thenReturn(true);
        when(level.getGameRules()).thenReturn(rules);
        when(rules.get(GameRules.RANDOM_TICK_SPEED)).thenReturn(3);
        when(rules.get(GameRules.SPAWN_MOBS)).thenReturn(false);
        when(level.getRandom()).thenReturn(RandomSource.create(1L));
        when(level.getServer()).thenReturn(server);
        when(level.moonrise$getPlayerChunkLoader()).thenReturn(loader);
        var lookup = mock(EntityLookup.class);
        var entity = mock(Entity.class);
        doReturn(EntityTypes.ITEM).when(entity).getType();
        when(level.moonrise$getEntityLookup()).thenReturn(lookup);
        when(lookup.getEntityCount()).thenReturn(1);
        when(lookup.getAll()).thenAnswer(call -> {
            assertTrue(AsyncWorldTicker.full(level));
            return List.of(entity);
        });
        var chunk = mock(LevelChunk.class);
        var ticking = new ReferenceList<>(new LevelChunk[0]);
        ticking.add(chunk);
        when(level.moonrise$getEntityTickingChunks()).thenReturn(ticking);
        var cache = cache(level);
        var map = mock(ChunkMap.class);
        var tickets = mock(TicketStorage.class);
        var distance = mock(DistanceManager.class);
        when(distance.getNaturalSpawnChunkCount()).thenReturn(7);
        set(cache, "chunkMap", map);
        set(cache, "ticketStorage", tickets);
        set(cache, "distanceManager", distance);
        set(cache, "lastChunkPos", new long[4]);
        set(cache, "lastChunkStatus", new ChunkStatus[4]);
        set(cache, "lastChunk", new ChunkAccess[4]);
        set(cache, "pendingNaturalSpawnCount", new NaturalSpawnCountPipeline.Pending());
        set(cache, "shuffleRandom", new SimpleThreadUnsafeRandom(0L));
        set(cache, "spawningChunks", new ObjectArrayList<LevelChunk>());
        set(cache, "chunkHoldersToBroadcast", new HashSet<>());
        doAnswer(call -> { assertTrue(AsyncWorldTicker.full(level)); return false; }).when(cache).runDistanceManagerUpdates();
        doAnswer(call -> { assertTrue(AsyncWorldTicker.full(level)); return null; }).when(loader).tick();
        doAnswer(call -> {
            assertTrue(AsyncWorldTicker.full(level));
            call.<List<LevelChunk>>getArgument(0).add(chunk);
            return null;
        }).when(map).collectSpawningChunks(anyList());
        doAnswer(call -> { assertTrue(AsyncWorldTicker.full(level)); return null; }).when(level).tickThunder(chunk);
        doAnswer(call -> { assertTrue(AsyncWorldTicker.full(level)); return null; }).when(level).tickChunk(chunk, 3);
        doCallRealMethod().when(server).moonrise$executeMidTickTasks();
        doAnswer(call -> { assertSame(primary, Thread.currentThread()); return List.of(); }).when(server).getAllLevels();

        try (var pool = workers()) {
            AsyncWorldTicker.tickFull(pool, List.of(level), world -> {
                cache.tick(() -> true, true);
                assertEquals(7, cache.getLastSpawnState().getSpawnableChunkCount());
                NaturalSpawner.captureNaturalSpawnCounts(level, (key, output) -> fail(), true);
            });
        }
        verify(tickets).purgeStaleTickets(map);
        verify(cache).runDistanceManagerUpdates();
        verify(loader).tick();
        verify(lookup, times(2)).getAll();
        verify(entity, times(2)).getType();
        verify(chunk).incrementInhabitedTime();
        verify(level).tickThunder(chunk);
        verify(level).tickChunk(chunk, 3);
        verify(server).getAllLevels();
    }

    @Test
    void chunkFutureCanCompleteFromThePrimaryQueueWithoutGivingWorkersDrainPermission() throws Exception {
        var task = new FutureTask<Void>(() -> {
            var primary = Thread.currentThread();
            var level = mock(ServerLevel.class);
            when(level.dimension()).thenReturn(Level.OVERWORLD);
            var scheduler = mock(ChunkTaskScheduler.class, CALLS_REAL_METHODS);
            when(level.moonrise$getChunkTaskScheduler()).thenReturn(scheduler);
            set(scheduler, "world", level);
            set(scheduler, "mainThreadExecutor", new PrioritisedTaskQueue());
            var manager = mock(ChunkHolderManager.class);
            set(manager, "ticketLockArea", new ReentrantAreaLock(6));
            set(scheduler, "chunkHolderManager", manager);
            set(scheduler, "schedulingLockArea", new ReentrantAreaLock(6));
            var cache = cache(level);
            var constructor = ServerChunkCache.MainThreadExecutor.class.getDeclaredConstructor(ServerChunkCache.class, Level.class);
            constructor.setAccessible(true);
            set(cache, "mainThread", primary);
            set(cache, "mainThreadProcessor", constructor.newInstance(cache, level));
            var chunk = mock(LevelChunk.class);
            var lock = new java.util.concurrent.locks.ReentrantLock();
            doAnswer(call -> {
                if (AsyncWorldTicker.full(level)) return call.callRealMethod();
                assertSame(primary, Thread.currentThread());
                assertFalse(lock.isLocked());
                Consumer<ChunkAccess> done = call.getArgument(5);
                cache.mainThreadProcessor.schedule(() -> {
                    assertSame(primary, Thread.currentThread());
                    done.accept(chunk);
                });
                return null;
            }).when(scheduler).scheduleChunkLoad(eq(5), eq(7), eq(ChunkStatus.FULL), eq(true), any(Priority.class), any());
            try (var pool = workers()) {
                AsyncWorldTicker.tickFull(pool, List.of(level), world -> {
                    var held = scheduler.schedulingLockArea.lock(5, 7, ChunkTaskScheduler.getAccessRadius(ChunkStatus.FULL));
                    try {
                        assertThrows(IllegalStateException.class, () -> cache.getChunkFuture(5, 7, ChunkStatus.FULL, true));
                    } finally {
                        scheduler.schedulingLockArea.unlock(held);
                    }
                    var future = cache.getChunkFuture(5, 7, ChunkStatus.FULL, true);
                    assertTrue(future.isDone());
                    assertSame(chunk, future.join().orElse(null));
                    CompletableFuture<ChunkResult<ChunkAccess>> pending;
                    lock.lock();
                    try {
                        pending = cache.getChunkFutureMainThread(5, 7, ChunkStatus.FULL, true);
                        assertFalse(pending.isDone());
                        assertTrue(scheduler.snowball$hasPendingMainThreadTasks());
                    } finally {
                        lock.unlock();
                    }
                    cache.mainThreadProcessor.managedBlock(pending::isDone);
                    assertSame(chunk, pending.join().orElse(null));
                    assertFalse(TickThread.isTickThread());
                    assertTrue(AsyncWorldTicker.full(world));
                });
                pool.tick(List.of(level), world -> {
                    assertTrue(cache.getChunkFuture(5, 7, ChunkStatus.FULL, true).isCompletedExceptionally());
                    assertThrows(IllegalStateException.class, cache::pollTask);
                });
            }
            return null;
        });
        var primary = new TickThread(task, "chunk test primary");
        primary.setDaemon(true);
        primary.start();
        task.get(15, TimeUnit.SECONDS);
    }

    private static ParallelWorldTicker<ServerLevel> workers() {
        return new ParallelWorldTicker<>(1, task -> new TickThread.WorldTickThread(task, "active chunk worker"));
    }

    private static ServerChunkCache cache(ServerLevel level) throws Exception {
        var cache = mock(ServerChunkCache.class, CALLS_REAL_METHODS);
        set(cache, "level", level);
        return cache;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        var type = target instanceof ServerChunkCache ? ServerChunkCache.class
            : target instanceof ChunkHolderManager ? ChunkHolderManager.class : ChunkTaskScheduler.class;
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
