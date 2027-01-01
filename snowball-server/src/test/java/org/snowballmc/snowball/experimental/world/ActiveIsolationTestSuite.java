package org.snowballmc.snowball.experimental.world;

import io.papermc.paper.configuration.WorldConfiguration;
import io.papermc.paper.entity.activation.ActivationRange;
import io.papermc.paper.entity.activation.ActivationType;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DispenserBlock;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.spigotmc.SpigotWorldConfig;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(20)
class ActiveIsolationTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void overlappingScansUseTheirOwnPlayerBounds() throws Exception {
        var worlds = List.of(mock(ServerLevel.class), mock(ServerLevel.class));
        var targets = List.of(mock(Entity.class), mock(Entity.class));
        var scanned = new CyclicBarrier(2);
        var configField = Level.class.getDeclaredField("spigotConfig");
        var typeField = Entity.class.getDeclaredField("activationType");
        configField.setAccessible(true);
        typeField.setAccessible(true);
        for (int i = 0; i < worlds.size(); ++i) {
            var level = worlds.get(i);
            var target = targets.get(i);
            var spigot = mock(SpigotWorldConfig.class);
            spigot.simulationDistance = 10;
            spigot.miscActivationRange = 8;
            configField.set(level, spigot);
            var config = mock(WorldConfiguration.class);
            config.entities = config.new Entities();
            config.entities.markers = config.entities.new Markers();
            doReturn(config).when(level).paperConfig();
            doReturn(384).when(level).getHeight();
            var player = mock(ServerPlayer.class);
            var box = new AABB(i * 100, 0, 0, i * 100 + 1, 2, 1);
            doReturn(box).when(player).getBoundingBox();
            doReturn(List.of(player)).when(level).players();
            typeField.set(target, ActivationType.MISC);
            target.activatedTick = MinecraftServer.currentTick - 1L;
            doReturn(box.move(4, 0, 0)).when(target).getBoundingBox();
            doAnswer(call -> {
                assertTrue(AsyncWorldTicker.full(level));
                assertEquals(box.inflate(8, 384, 8), call.getArgument(1, AABB.class));
                scanned.await(5, TimeUnit.SECONDS); // Both scans have populated their bounds before either checks its target.
                return List.of(target);
            }).when(level).getEntities(isNull(Entity.class), any(AABB.class), any());
        }
        try (var pool = new ParallelWorldTicker<ServerLevel>(2, Thread::new)) {
            AsyncWorldTicker.tickFull(pool, worlds, ActivationRange::activateEntities);
        }
        for (var target : targets) assertEquals(MinecraftServer.currentTick, target.activatedTick);
    }

    @Test
    void nestedFailingWireQueryRestoresOnlyItsOwnSuppression() {
        var first = mock(ServerLevel.class);
        var second = mock(ServerLevel.class);
        var wire = (RedstoneWireBlock) Blocks.REDSTONE_WIRE;
        var state = wire.defaultBlockState().setValue(RedstoneWireBlock.POWER, 11);
        var suppressed = new CountDownLatch(1);
        var observed = new CountDownLatch(1);
        doReturn(7).when(first).getBestNeighborSignal(BlockPos.ZERO.above());
        doAnswer(call -> {
            assertFalse(state.isSignalSource());
            suppressed.countDown();
            assertTrue(observed.await(5, TimeUnit.SECONDS));
            assertEquals(7, wire.getBlockSignal(first, BlockPos.ZERO.above()));
            assertFalse(state.isSignalSource());
            assertEquals(0, state.getDirectSignal(first, BlockPos.ZERO, Direction.UP));
            throw new IllegalStateException("injected");
        }).when(first).getBestNeighborSignal(BlockPos.ZERO);
        try (var pool = new ParallelWorldTicker<ServerLevel>(2, Thread::new)) {
            AsyncWorldTicker.tickFull(pool, List.of(first, second), level -> {
                if (level == first) {
                    assertThrows(IllegalStateException.class, () -> wire.getBlockSignal(first, BlockPos.ZERO));
                    assertTrue(state.isSignalSource());
                } else {
                    try {
                        assertTrue(suppressed.await(5, TimeUnit.SECONDS));
                        assertTrue(state.isSignalSource());
                        assertEquals(11, state.getDirectSignal(second, BlockPos.ZERO, Direction.UP));
                    } catch (InterruptedException interrupted) {
                        throw new AssertionError(interrupted);
                    } finally {
                        observed.countDown();
                    }
                }
            });
        }
        assertTrue(state.isSignalSource());
    }

    @Test
    void dispenserAndReentrantDropperUseTheCoordinator() {
        var first = mock(ServerLevel.class);
        var second = mock(ServerLevel.class);
        var coordinator = Thread.currentThread();
        var dispenser = (DispenserBlock) Blocks.DISPENSER;
        var dropper = (DispenserBlock) Blocks.DROPPER;
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            dropper.dispenseFrom(second, dropper.defaultBlockState(), BlockPos.ZERO);
            return Optional.empty();
        }).when(first).getBlockEntity(BlockPos.ZERO, BlockEntityTypes.DISPENSER);
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            return Optional.empty();
        }).when(second).getBlockEntity(BlockPos.ZERO, BlockEntityTypes.DROPPER);
        try (var pool = new ParallelWorldTicker<ServerLevel>(2, Thread::new)) {
            AsyncWorldTicker.tickFull(pool, List.of(first, second), level -> {
                var block = level == first ? dispenser : dropper;
                block.dispenseFrom(level, block.defaultBlockState(), BlockPos.ZERO);
                assertTrue(AsyncWorldTicker.full(level));
            });
        }
        verify(first).getBlockEntity(BlockPos.ZERO, BlockEntityTypes.DISPENSER);
        verify(second, times(2)).getBlockEntity(BlockPos.ZERO, BlockEntityTypes.DROPPER);
    }

    @Test
    void sharedScoreUpdatesAndBroadcastsAreAtomicOnCoordinator() throws Exception {
        var coordinator = Thread.currentThread();
        var server = mock(MinecraftServer.class);
        var players = mock(PlayerList.class);
        var realPlayers = PlayerList.class.getDeclaredField("realPlayers");
        realPlayers.setAccessible(true);
        realPlayers.set(players, List.of());
        doReturn(players).when(server).getPlayerList();
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread(), "broadcast on worker");
            return List.of();
        }).when(players).getPlayers();
        var board = new ServerScoreboard(server) {
            @Override
            protected void setDirty() {
                assertSame(coordinator, Thread.currentThread(), "dirty flag changed on worker");
                super.setDirty();
            }
        };
        var holder = ScoreHolder.forNameOnly("shared");
        var objective = board.addObjective("shared", ObjectiveCriteria.HEALTH, Component.literal("health"),
            ObjectiveCriteria.RenderType.INTEGER, false, null);
        board.setDisplayObjective(DisplaySlot.SIDEBAR, objective);
        var shared = board.getOrCreatePlayerScore(holder, objective, true);
        try (var pool = new ParallelWorldTicker<Object>(2, Thread::new)) {
            AsyncWorldTicker.tickFull(pool, List.of(new Object(), new Object()), world -> {
                board.forAllObjectives(ObjectiveCriteria.HEALTH, holder, score -> {
                    assertSame(coordinator, Thread.currentThread());
                    score.increment(); // The criteria update retains forceWritable for read-only objectives.
                });
                for (int i = 0; i < 10; i++) shared.increment();
                var readOnly = board.getOrCreatePlayerScore(holder, objective);
                assertThrows(IllegalStateException.class, () -> readOnly.set(0));
                shared.unlock();
            });
        }
        assertEquals(22, shared.get());
        assertFalse(shared.locked());
        verify(players, times(22)).getPlayers();
    }

    @Test
    void unmatchedCriteriaAndAbsentEntriesDoNotWaitForAnotherOwner() {
        var board = new Scoreboard();
        var holder = ScoreHolder.forNameOnly("absent");
        var first = new Object();
        var complete = new CountDownLatch(1);
        try (var pool = new ParallelWorldTicker<Object>(2, Thread::new)) {
            AsyncWorldTicker.tickFull(pool, List.of(first, new Object()), world -> {
                if (world == first) {
                    board.forAllObjectives(ObjectiveCriteria.HEALTH, holder, score -> fail("unexpected score"));
                    assertNull(board.getObjective("missing"));
                    assertFalse(board.removePlayerFromTeam("absent"));
                    board.resetAllPlayerScores(holder);
                    complete.countDown();
                } else {
                    try {
                        assertTrue(complete.await(5, TimeUnit.SECONDS), "empty scoreboard path requested a handoff");
                    } catch (InterruptedException interrupted) {
                        throw new AssertionError(interrupted);
                    }
                }
            });
        }
    }
}
