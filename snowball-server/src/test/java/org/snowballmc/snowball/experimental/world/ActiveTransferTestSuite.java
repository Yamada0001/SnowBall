package org.snowballmc.snowball.experimental.world;

import ca.spottedleaf.moonrise.common.util.TickThread;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Portal;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Location;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.snowballmc.snowball.LeavesConfig;
import org.snowballmc.snowball.bot.ServerBot;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(30)
class ActiveTransferTestSuite {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static ParallelWorldTicker<ServerLevel> pool() {
        return new ParallelWorldTicker<>(2, task -> new TickThread.WorldTickThread(task, "transfer test"));
    }

    private static TeleportTransition to(ServerLevel level) {
        return new TeleportTransition(level, Vec3.ZERO, Vec3.ZERO, 0, 0, TeleportTransition.DO_NOTHING);
    }

    // Expose the real portal processing path without changing the Leaves vanillaPortalHandle setting.
    abstract static class PortalEntity extends Entity {
        PortalEntity(EntityType<?> type, Level level) { super(type, level); }
        @Override public void handlePortal() { super.handlePortal(); }
    }

    @Test
    void readyPortalResolvesAndTransfersOnCoordinatorBeforeOwnerContinues() {
        var coordinator = Thread.currentThread();
        var source = mock(ServerLevel.class);
        var target = mock(ServerLevel.class);
        doReturn(Level.OVERWORLD).when(source).dimension();
        doReturn(Level.NETHER).when(target).dimension();
        var entity = mock(PortalEntity.class, CALLS_REAL_METHODS);
        doReturn(source).when(entity).level();
        doReturn(true).when(entity).canUsePortal(false);
        doReturn(300).when(entity).getDimensionChangingDelay();
        doReturn(true).when(entity).canTeleport(source, target);
        var transition = to(target);
        var calls = new ArrayList<String>();
        Portal portal = (level, traveller, pos) -> {
            assertSame(coordinator, Thread.currentThread());
            assertFalse(AsyncWorldTicker.isFullWorker());
            calls.add("destination");
            return transition;
        };
        entity.portalProcess = new PortalProcessor(portal, BlockPos.ZERO);
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            calls.add("permission");
            return true;
        }).when(source).isAllowedToEnterPortal(target);
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            calls.add("teleport");
            return null; // cancelled by a listener
        }).when(entity).teleport(transition);
        try (var ticker = pool()) {
            AsyncWorldTicker.tickFull(ticker, List.of(source, target), world -> {
                if (world == source) {
                    entity.handlePortal();
                    assertTrue(AsyncWorldTicker.full(source));
                    assertFalse(AsyncWorldTicker.full(target));
                    assertEquals(List.of("destination", "permission", "teleport"), calls);
                } else {
                    AsyncWorldTicker.checkpoint();
                }
            });
        }
        verify(entity).setPortalCooldown();
        verify(entity).teleport(transition);
    }

    @Test
    void directEntityAndPlayerChecksAndConnectionTeleportStayOnCoordinator() {
        var coordinator = Thread.currentThread();
        var source = mock(ServerLevel.class);
        var target = mock(ServerLevel.class);
        var entity = mock(Entity.class);
        var player = mock(ServerPlayer.class);
        var transition = to(target);
        entity.valid = true;
        doCallRealMethod().when(entity).teleport(transition);
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            return true;
        }).when(entity).isAlive();
        doReturn(source).when(entity).level();
        doReturn(true).when(entity).isRemoved();
        doCallRealMethod().when(player).teleport(transition);
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            return true;
        }).when(player).isSleeping();
        player.connection = mock(ServerGamePacketListenerImpl.class);
        doCallRealMethod().when(player).teleportRelative(1, 2, 3);
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            return null;
        }).when(player.connection).teleport(any(PositionMoveRotation.class), eq(Relative.ALL));
        try (var ticker = pool()) {
            AsyncWorldTicker.tickFull(ticker, List.of(source), world -> {
                assertNull(entity.teleport(transition));
                assertNull(player.teleport(transition));
                player.teleportRelative(1, 2, 3);
                assertTrue(AsyncWorldTicker.full(source));
            });
        }
        verify(entity).isAlive();
        verify(player).isSleeping();
        verify(player.connection).teleport(any(PositionMoveRotation.class), eq(Relative.ALL));
    }

    @Test
    void spectatorPortalLookupsAreGuardedEvenWithoutPortalProcessor() {
        var coordinator = Thread.currentThread();
        var source = mock(ServerLevel.class);
        var server = mock(MinecraftServer.class);
        var player = mock(ServerPlayer.class);
        doReturn(server).when(source).getServer();
        var unavailable = new IllegalStateException("nether lookup failed");
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            throw unavailable;
        }).when(server).getLevel(Level.NETHER);
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            return null; // end not loaded
        }).when(server).getLevel(Level.END);
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            return null; // gateway removed
        }).when(source).getBlockEntity(BlockPos.ZERO);
        try (var ticker = pool()) {
            AsyncWorldTicker.tickFull(ticker, List.of(source), world -> {
                assertSame(unavailable, assertThrows(IllegalStateException.class,
                    () -> ((Portal) Blocks.NETHER_PORTAL).getPortalDestination(world, player, BlockPos.ZERO)));
                assertNull(((Portal) Blocks.END_PORTAL).getPortalDestination(world, player, BlockPos.ZERO));
                assertNull(((Portal) Blocks.END_GATEWAY).getPortalDestination(world, player, BlockPos.ZERO));
            });
        }
        verify(server).getLevel(Level.END);
        verify(source).getBlockEntity(BlockPos.ZERO);
    }

    @Test
    void craftTeleportResolvesForeignEntityAndStartsButDoesNotAwaitChunkLoadOnCoordinator() {
        var coordinator = Thread.currentThread();
        var source = mock(ServerLevel.class);
        var target = mock(ServerLevel.class);
        var craftWorld = mock(CraftWorld.class);
        doReturn(target).when(craftWorld).getHandle();
        var location = new Location(craftWorld, 1, 2, 3);
        var destination = mock(org.bukkit.entity.Entity.class);
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            return location;
        }).when(destination).getLocation();
        var wrapper = mock(CraftEntity.class, CALLS_REAL_METHODS);
        var handle = mock(Entity.class);
        wrapper.setHandle(handle);
        var box = new AABB(1, 2, 3, 2, 3, 4);
        doReturn(box).when(handle).getBoundingBoxAt(1, 2, 3);
        var loads = new AtomicInteger();
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            loads.incrementAndGet();
            return null;
        }).when(target).loadChunksForMoveAsync(eq(box), any(), any());
        try (var ticker = pool()) {
            AsyncWorldTicker.tickFull(ticker, List.of(source, target), world -> {
                if (world != source) return;
                assertFalse(wrapper.teleport(destination, TeleportCause.PLUGIN)); // invalid entity
                assertFalse(wrapper.teleportAsync(location, TeleportCause.PLUGIN).isDone());
                assertEquals(1, loads.get());
            });
        }
        verify(destination).getLocation();
    }

    @Test
    void movementRequiresTheExactFullWorldOwner() throws ReflectiveOperationException {
        var source = mock(ServerLevel.class);
        var foreign = mock(ServerLevel.class);
        var entity = mock(Entity.class);
        var delta = new Vec3(1, 2, 3);
        // Mockito bypasses the constructor, so initialise the watchdog lock used by the real move method.
        var lock = Entity.class.getField("posLock");
        lock.setAccessible(true);
        lock.set(entity, new Object());
        entity.noPhysics = true;
        doCallRealMethod().when(entity).level();
        doCallRealMethod().when(entity).setLevel(source);
        entity.setLevel(source);
        doCallRealMethod().when(entity).move(MoverType.PLAYER, delta);
        try (var ticker = pool()) {
            AsyncWorldTicker.tickFull(ticker, List.of(source), world -> entity.move(MoverType.PLAYER, delta));
            AsyncWorldTicker.tickFull(ticker, List.of(foreign), world ->
                assertThrows(IllegalStateException.class, () -> entity.move(MoverType.PLAYER, delta)));
            ticker.tick(List.of(source), world ->
                assertThrows(IllegalStateException.class, () -> entity.move(MoverType.PLAYER, delta)));
        }
        verify(entity).setPos(1, 2, 3);
    }

    @Test
    void vanillaPortalCountsAtBaseTickButDoesNotTransferUntilPostTick() {
        var coordinator = Thread.currentThread();
        var source = mock(ServerLevel.class);
        var entity = mock(Entity.class);
        doReturn(source).when(entity).level();
        doReturn(true).when(source).isClientSide(); // no client fire flag data on the constructor-free mock
        doReturn(true).when(entity).isAlive();
        doReturn(true).when(entity).canUsePortal(false);
        doCallRealMethod().when(entity).baseTick();
        doCallRealMethod().when(entity).postTick();
        var commits = new AtomicInteger();
        entity.portalProcess = new PortalProcessor((world, traveller, pos) -> {
            assertSame(coordinator, Thread.currentThread());
            commits.incrementAndGet();
            return null;
        }, BlockPos.ZERO);
        boolean original = LeavesConfig.fix.vanillaPortalHandle;
        try (var ticker = pool()) {
            LeavesConfig.fix.vanillaPortalHandle = true;
            AsyncWorldTicker.tickFull(ticker, List.of(source), world -> {
                entity.baseTick();
                assertEquals(1, entity.portalProcess.getPortalTime());
                verify(entity).setPortalCooldown();
                assertEquals(0, commits.get());
                entity.postTick();
                entity.postTick();
                assertEquals(1, commits.get());
            });
        } finally {
            LeavesConfig.fix.vanillaPortalHandle = original;
        }
        verify(entity).setPortalCooldown();
    }

    @Test
    void pearlReadsForeignOwnerAndDeathRuleOnlyOnCoordinator() {
        var coordinator = Thread.currentThread();
        var source = mock(ServerLevel.class);
        var target = mock(ServerLevel.class);
        var owner = mock(ServerPlayer.class);
        var pearl = mock(ThrownEnderpearl.class);
        var id = UUID.randomUUID();
        pearl.owner = EntityReference.of(id);
        doCallRealMethod().when(pearl).tick();
        doReturn(source).when(pearl).level();
        doReturn(Vec3.ZERO).when(pearl).position();
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            return owner;
        }).when(source).getEntityInAnyDimension(id);
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            return false;
        }).when(owner).isAlive();
        doReturn(target).when(owner).level();
        var rules = mock(GameRules.class);
        doReturn(rules).when(target).getGameRules();
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            return true;
        }).when(rules).get(GameRules.ENDER_PEARLS_VANISH_ON_DEATH);
        try (var ticker = pool()) {
            AsyncWorldTicker.tickFull(ticker, List.of(source, target), world -> {
                if (world == source) pearl.tick();
            });
        }
        verify(pearl).discard(org.bukkit.event.entity.EntityRemoveEvent.Cause.DESPAWN);
        verify(rules).get(GameRules.ENDER_PEARLS_VANISH_ON_DEATH);
    }

    @Test
    void earlierBotTransferInvalidatesQueuedSourceTick() {
        var coordinator = Thread.currentThread();
        var source = mock(ServerLevel.class);
        var target = mock(ServerLevel.class);
        doReturn(Level.OVERWORLD).when(source).dimension();
        doReturn(Level.END).when(target).dimension();
        var current = new AtomicReference<>(source);
        var bot = mock(ServerBot.class);
        var transition = to(target);
        doCallRealMethod().when(bot).tick();
        doCallRealMethod().when(bot).teleport(transition);
        doAnswer(call -> current.get()).when(bot).level();
        doAnswer(call -> {
            assertSame(coordinator, Thread.currentThread());
            assertTrue(current.compareAndSet(source, target));
            return null;
        }).when(bot).setServerLevel(target);
        try (var ticker = pool()) {
            // Both workers yield in one phase. The target's request precedes the source's tick in batch order.
            AsyncWorldTicker.tickFull(ticker, List.of(target, source), world -> {
                if (world == target) assertSame(bot, bot.teleport(transition));
                else bot.tick();
            });
        }
        assertSame(target, current.get());
        verify(source).removePlayerImmediately(bot, Entity.RemovalReason.CHANGED_DIMENSION);
        verify(target).addDuringTeleport(bot);
        verify(bot, never()).isAlive();
    }

    @Test
    void ordinaryPoolWorkerDoesNotAcquireTheTransferBridge() {
        var source = mock(ServerLevel.class);
        var player = mock(ServerPlayer.class);
        var transition = to(source);
        doCallRealMethod().when(player).teleport(transition);
        doAnswer(call -> {
            assertTrue(ParallelWorldTicker.owns(source));
            assertFalse(AsyncWorldTicker.isFullWorker());
            return true;
        }).when(player).isSleeping();
        try (var ticker = pool()) {
            ticker.tick(List.of(source), world -> assertNull(player.teleport(transition)));
        }
        verify(player).isSleeping();
    }
}
