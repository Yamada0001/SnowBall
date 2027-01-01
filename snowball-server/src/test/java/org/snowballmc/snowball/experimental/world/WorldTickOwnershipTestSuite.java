package org.snowballmc.snowball.experimental.world;

import ca.spottedleaf.moonrise.common.util.TickThread;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

@Timeout(15)
class WorldTickOwnershipTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void worldWorkerIsNotPrimaryAndCannotWaitForChunksOrReadForeignChunkCaches() throws Exception {
        ServerLevel first = world(Level.OVERWORLD);
        ServerLevel second = world(Level.NETHER);
        ServerChunkCache ownChunks = chunkCache(first);
        ServerChunkCache foreignChunks = chunkCache(second);
        var unownedAtExit = new AtomicBoolean();

        try (var ticker = new ParallelWorldTicker<ServerLevel>(1, work -> new TickThread.WorldTickThread(() -> {
            work.run();
            unownedAtExit.set(!TickThread.isTickThreadFor(first) && !TickThread.isTickThreadFor(second));
        }, "world ownership test"))) {
            ticker.tick(List.of(first), level -> {
                assertTrue(TickThread.isWorldTickThread());
                assertFalse(TickThread.isTickThread());
                assertTrue(TickThread.isTickThreadFor(first, BlockPos.ZERO));
                assertFalse(TickThread.isTickThreadFor(second, BlockPos.ZERO));
                assertThrows(IllegalStateException.class, () -> foreignChunks.getChunkNow(0, 0));
                var pending = ownChunks.getChunkFuture(0, 0, ChunkStatus.FULL, true);
                assertTrue(pending.isCompletedExceptionally());
                assertInstanceOf(IllegalStateException.class, assertThrows(CompletionException.class, pending::join).getCause());
            });
        }
        assertTrue(unownedAtExit.get());
    }

    @Test
    void pluginServerPreparesInParallelThenTicksEachWorldOnceOnCoordinator() throws Exception {
        var server = mock(net.minecraft.server.MinecraftServer.class);
        var craft = mock(org.bukkit.craftbukkit.CraftServer.class);
        var plugins = mock(org.bukkit.plugin.PluginManager.class);
        doReturn(plugins).when(craft).getPluginManager();
        doReturn(new org.bukkit.plugin.Plugin[]{mock(org.bukkit.plugin.Plugin.class)}).when(plugins).getPlugins();
        server.server = craft;
        var rate = mock(net.minecraft.server.ServerTickRateManager.class);
        doReturn(true).when(rate).runsNormally();
        var first = world(Level.OVERWORLD);
        var second = world(Level.NETHER);
        var levels = List.of(first, second);
        doReturn(levels).when(server).getAllLevels();
        var type = net.minecraft.server.MinecraftServer.class;
        set(type, server, "levels", java.util.Map.of(Level.OVERWORLD, first, Level.NETHER, second));
        set(type, server, "running", true);
        set(type, server, "tickRateManager", rate);
        set(type, server, "snowball$parallelWorldTickPilot", true);
        set(type, server, "snowball$worldTickWorkerCount", 2);
        var barrier = new java.util.concurrent.CountDownLatch(2);
        var completed = new java.util.concurrent.atomic.AtomicInteger();
        var coordinator = Thread.currentThread();
        var commits = new java.util.ArrayList<ServerLevel>();
        for (var level : levels) {
            set(Level.class, level, "explosionDensityCache", new java.util.HashMap<>());
            doReturn(true).when(level).snowball$needsTickPreparation();
            org.mockito.Mockito.doAnswer(call -> {
                assertTrue(TickThread.isWorldTickThread());
                assertTrue(ParallelWorldTicker.owns(level));
                barrier.countDown();
                assertTrue(barrier.await(5, java.util.concurrent.TimeUnit.SECONDS));
                completed.incrementAndGet();
                return null;
            }).when(level).snowball$prepareScheduledTicks();
            org.mockito.Mockito.doAnswer(call -> {
                assertTrue(coordinator == Thread.currentThread());
                assertTrue(completed.get() == 2);
                commits.add(level);
                return null;
            }).when(level).tick(org.mockito.ArgumentMatchers.any(java.util.function.BooleanSupplier.class));
        }
        var method = type.getDeclaredMethod("snowball$tickLevels", java.util.function.BooleanSupplier.class,
            net.minecraft.util.profiling.ProfilerFiller.class);
        method.setAccessible(true);
        try {
            method.invoke(server, (java.util.function.BooleanSupplier) () -> true, net.minecraft.util.profiling.Profiler.get());
            org.junit.jupiter.api.Assertions.assertEquals(levels, commits);
        } finally {
            var field = type.getDeclaredField("snowball$worldTicker");
            field.setAccessible(true);
            if (field.get(server) instanceof ParallelWorldTicker<?> pool) pool.close();
        }
    }

    @Test
    void fullServerOverlapsScheduledBlocksChunksPlayersAndBlockEntities() throws Exception {
        var server = mock(net.minecraft.server.MinecraftServer.class);
        var craft = mock(org.bukkit.craftbukkit.CraftServer.class);
        var plugins = mock(org.bukkit.plugin.PluginManager.class);
        doReturn(plugins).when(craft).getPluginManager();
        doReturn(new org.bukkit.plugin.Plugin[]{mock(org.bukkit.plugin.Plugin.class)}).when(plugins).getPlugins();
        server.server = craft;
        var rate = mock(net.minecraft.server.ServerTickRateManager.class);
        doReturn(true).when(rate).runsNormally();
        var levels = List.of(world(Level.OVERWORLD), world(Level.NETHER));
        var type = net.minecraft.server.MinecraftServer.class;
        doReturn(levels).when(server).getAllLevels();
        set(type, server, "levels", java.util.Map.of(Level.OVERWORLD, levels.getFirst(), Level.NETHER, levels.getLast()));
        set(type, server, "running", true);
        set(type, server, "snowball$parallelWorldTickPilot", true);
        set(type, server, "snowball$activeWorlds", true);
        set(type, server, "snowball$worldTickWorkerCount", 2);
        var phases = new java.util.concurrent.CyclicBarrier(2);
        var hits = new java.util.concurrent.atomic.AtomicInteger();
        var coordinator = Thread.currentThread();
        java.util.function.BooleanSupplier budget = () -> true;
        var body = ServerLevel.class.getDeclaredMethod("snowball$tickBody", java.util.function.BooleanSupplier.class);
        body.setAccessible(true);
        for (var level : levels) {
            set(ServerLevel.class, level, "server", server);
            set(Level.class, level, "explosionDensityCache", new java.util.HashMap<>());
            var source = mock(ServerChunkCache.class);
            set(ServerLevel.class, level, "chunkSource", source);
            var random = mock(net.minecraft.world.level.levelgen.RandomState.class);
            doReturn(random).when(source).randomState();
            doReturn(source).when(level).getChunkSource();
            doReturn(rate).when(level).tickRateManager();
            doReturn(mock(net.minecraft.world.attribute.EnvironmentAttributeSystem.class)).when(level).environmentAttributes();
            doReturn(mock(net.minecraft.world.level.border.WorldBorder.class)).when(level).getWorldBorder();
            var rules = mock(net.minecraft.world.level.gamerules.GameRules.class);
            doReturn(100).when(rules).get(net.minecraft.world.level.gamerules.GameRules.PLAYERS_SLEEPING_PERCENTAGE);
            doReturn(rules).when(level).getGameRules();
            set(ServerLevel.class, level, "sleepStatus", mock(net.minecraft.server.players.SleepStatus.class));
            set(ServerLevel.class, level, "raids", mock(net.minecraft.world.entity.raid.Raids.class));
            set(ServerLevel.class, level, "debugSynchronizers", mock(net.minecraft.util.debug.LevelDebugSynchronizers.class));
            set(ServerLevel.class, level, "blockEvents", new it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet<>());
            set(ServerLevel.class, level, "blockEventsToReschedule", new java.util.ArrayList<>());
            var config = mock(io.papermc.paper.configuration.WorldConfiguration.class);
            config.environment = config.new Environment();
            config.unsupportedSettings = config.new UnsupportedSettings();
            config.unsupportedSettings.ticking = config.unsupportedSettings.new Ticking();
            doReturn(config).when(level).paperConfig();
            var spigot = mock(org.spigotmc.SpigotWorldConfig.class);
            spigot.ignoreSpectatorActivation = true;
            set(Level.class, level, "spigotConfig", spigot);
            var player = mock(net.minecraft.server.level.ServerPlayer.class);
            doReturn(true).when(player).isSpectator();
            doReturn(level).when(player).level();
            doReturn(net.minecraft.core.Holder.direct(net.minecraft.world.entity.EntityTypes.PLAYER)).when(player).typeHolder();
            set(ServerLevel.class, level, "players", List.of(player));
            doReturn(List.of(player)).when(level).players();
            var entities = new net.minecraft.world.level.entity.EntityTickList();
            entities.add(player);
            set(ServerLevel.class, level, "entityTickList", entities);
            var blockTicks = new net.minecraft.world.ticks.LevelTicks<net.minecraft.world.level.block.Block>(pos -> true);
            blockTicks.addContainer(new net.minecraft.world.level.ChunkPos(0, 0), new net.minecraft.world.ticks.LevelChunkTicks<>());
            blockTicks.schedule(new net.minecraft.world.ticks.ScheduledTick<>(net.minecraft.world.level.block.Blocks.STONE, BlockPos.ZERO, 0L, 1L));
            set(ServerLevel.class, level, "blockTicks", blockTicks);
            set(ServerLevel.class, level, "fluidTicks", new net.minecraft.world.ticks.LevelTicks<>(pos -> true));
            var ticker = mock(net.minecraft.world.level.block.entity.TickingBlockEntity.class);
            doReturn(BlockPos.ZERO).when(ticker).getPos();
            doReturn(true).when(level).shouldTickBlocksAt(BlockPos.ZERO);
            var tickers = new org.snowballmc.snowball.optimizations.BlockEntityTickersList();
            tickers.add(ticker);
            set(Level.class, level, "blockEntityTickers", tickers);
            set(Level.class, level, "pendingBlockEntityTickers", new java.util.ArrayList<>());
            org.mockito.stubbing.Answer<Void> overlap = call -> {
                assertTrue(AsyncWorldTicker.full(level));
                assertFalse(TickThread.isTickThread());
                assertTrue(Thread.currentThread() != coordinator);
                phases.await(5, java.util.concurrent.TimeUnit.SECONDS);
                hits.incrementAndGet();
                return null;
            };
            org.mockito.Mockito.doAnswer(call -> {
                overlap.answer(call);
                return net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
            }).when(level).getBlockState(BlockPos.ZERO);
            org.mockito.Mockito.doAnswer(overlap).when(source).tick(budget, true);
            org.mockito.Mockito.doAnswer(overlap).when(player).tick();
            org.mockito.Mockito.doAnswer(overlap).when(ticker).tick();
            org.mockito.Mockito.doCallRealMethod().when(level).tick(budget);
            org.mockito.Mockito.doCallRealMethod().when(level).tickBlockEntities();
            org.mockito.Mockito.doCallRealMethod().when(level).guardEntityTick(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(player));
            org.mockito.Mockito.doCallRealMethod().when(level).tickNonPassenger(player);
            body.invoke(org.mockito.Mockito.doCallRealMethod().when(level), budget);
        }
        var method = type.getDeclaredMethod("snowball$tickLevels", java.util.function.BooleanSupplier.class,
            net.minecraft.util.profiling.ProfilerFiller.class);
        method.setAccessible(true);
        try {
            method.invoke(server, budget, net.minecraft.util.profiling.Profiler.get());
            org.junit.jupiter.api.Assertions.assertEquals(8, hits.get());
            assertTrue(ServerLevel.getCurrentlyTickingEntities().isEmpty());
            for (var level : levels) {
                org.mockito.Mockito.verify(level).tick(budget);
                org.mockito.Mockito.verify(level).snowball$recordFullTick(org.mockito.ArgumentMatchers.eq(0), org.mockito.ArgumentMatchers.longThat(ns -> ns > 0));
                org.mockito.Mockito.verify(level.getChunkSource().randomState()).garbageCollect();
            }
        } finally {
            var field = type.getDeclaredField("snowball$worldTicker");
            field.setAccessible(true);
            if (field.get(server) instanceof ParallelWorldTicker<?> pool) pool.close();
        }
    }

    @Test
    void staggeredClockPacketsReuseOnlyDefaultTimeAndSkipClosedWorlds() throws Exception {
        var type = net.minecraft.server.MinecraftServer.class;
        var server = mock(type);
        var level = world(Level.OVERWORLD);
        var clock = mock(net.minecraft.world.clock.ServerClockManager.class);
        doReturn(clock).when(level).clockManager();
        doReturn(1234L).when(level).getGameTime();
        doReturn(List.of(level)).when(server).getAllLevels();
        var players = new java.util.ArrayList<net.minecraft.server.level.ServerPlayer>();
        var sent = new java.util.ArrayList<net.minecraft.network.protocol.game.ClientboundSetTimePacket>();
        for (int id : new int[]{20, 40, 60, 80, 1}) {
            var player = mock(net.minecraft.server.level.ServerPlayer.class);
            player.relativeTime = id != 60;
            player.timeOffset = id == 80 ? 5L : 0L;
            player.connection = mock(net.minecraft.server.network.ServerGamePacketListenerImpl.class);
            doReturn(id).when(player).getId();
            doReturn(new net.minecraft.network.protocol.game.ClientboundSetTimePacket(1L, java.util.Map.of())).when(clock).createFullSyncPacket(player);
            org.mockito.Mockito.doAnswer(call -> { sent.add(call.getArgument(0)); return null; }).when(player.connection).send(org.mockito.ArgumentMatchers.any());
            players.add(player);
        }
        doReturn(players).when(level).players();
        var method = type.getDeclaredMethod("snowball$syncWorldTimes");
        method.setAccessible(true);
        method.invoke(server);
        org.junit.jupiter.api.Assertions.assertEquals(4, sent.size());
        assertTrue(sent.getFirst() == sent.get(1));
        assertTrue(sent.get(2) != sent.getFirst() && sent.get(3) != sent.getFirst());
        assertTrue(sent.stream().allMatch(packet -> packet.gameTime() == 1234L));
        set(type, server, "snowball$disableTimeReuse", true);
        method.invoke(server);
        assertTrue(sent.get(4) != sent.get(5));
        set(type, server, "tickCount", 19);
        method.invoke(server);
        org.junit.jupiter.api.Assertions.assertEquals(9, sent.size());
        level.snowball$unloading = true;
        method.invoke(server);
        org.junit.jupiter.api.Assertions.assertEquals(9, sent.size());
    }

    @Test
    void timingWindowsWrapAtFiveTenAndSixtySeconds() throws Exception {
        var world = world(Level.OVERWORLD);
        for (int seconds : new int[]{5, 10, 60}) {
            set(ServerLevel.class, world, "tickTimes" + seconds + "s", new net.minecraft.server.MinecraftServer.TickTimes(20 * seconds));
        }
        org.mockito.Mockito.doCallRealMethod().when(world).snowball$recordFullTick(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyLong());
        for (int i : new int[]{0, 100, 200, 1200}) world.snowball$recordFullTick(i, i + 1L);
        org.junit.jupiter.api.Assertions.assertEquals(1201L, world.tickTimes5s.getTimes()[0]);
        org.junit.jupiter.api.Assertions.assertEquals(101L, world.tickTimes10s.getTimes()[100]);
        org.junit.jupiter.api.Assertions.assertEquals(201L, world.tickTimes60s.getTimes()[200]);
        org.junit.jupiter.api.Assertions.assertEquals(1201L, world.tickTimes60s.getTimes()[0]);
    }

    private static void set(Class<?> type, Object target, String name, Object value) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static ServerLevel world(ResourceKey<Level> dimension) {
        ServerLevel world = mock(ServerLevel.class);
        doReturn(dimension).when(world).dimension();
        return world;
    }

    private static ServerChunkCache chunkCache(ServerLevel world) throws ReflectiveOperationException {
        // These fail-fast paths must return before they touch an executor or the unloaded cache.
        ServerChunkCache cache = mock(ServerChunkCache.class, CALLS_REAL_METHODS);
        Field owner = ServerChunkCache.class.getDeclaredField("level");
        owner.setAccessible(true);
        owner.set(cache, world);
        return cache;
    }
}
