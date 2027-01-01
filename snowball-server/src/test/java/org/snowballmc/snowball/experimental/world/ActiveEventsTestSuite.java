package org.snowballmc.snowball.experimental.world;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.manager.PaperPluginManagerImpl;
import io.papermc.paper.world.MapDataCache;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BaseCommandBlock;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SculkSpreader;
import net.minecraft.world.level.block.entity.SculkCatalystBlockEntity;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.command.CommandSender;
import org.bukkit.command.SimpleCommandMap;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.event.CraftEventFactory;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.server.BroadcastMessageEvent;
import org.bukkit.event.server.MapInitializeEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.event.weather.WeatherChangeEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.SimplePluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@Timeout(20)
class ActiveEventsTestSuite {
    private static Field serverField;
    private static Server previousServer;
    private static Plugin plugin;
    private final Listener listener = new Listener() {};

    @BeforeAll
    @SuppressWarnings("removal")
    static void setup() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        CraftServer server = mock(CraftServer.class);
        SimpleCommandMap commands = mock(SimpleCommandMap.class);
        var manager = new SimplePluginManager(server, commands);
        manager.paperPluginManager = new PaperPluginManagerImpl(server, commands, manager);
        doReturn(manager).when(server).getPluginManager();
        doReturn(Logger.getAnonymousLogger()).when(server).getLogger();
        doCallRealMethod().when(server).isPrimaryThread();
        doCallRealMethod().when(server).createWorld(any(WorldCreator.class));
        doCallRealMethod().when(server).unloadWorld(anyString(), org.mockito.ArgumentMatchers.anyBoolean());
        doCallRealMethod().when(server).unloadWorld(org.mockito.ArgumentMatchers.nullable(World.class), org.mockito.ArgumentMatchers.anyBoolean());
        doCallRealMethod().when(server).broadcast(any(Component.class), anyString());
        plugin = mock(Plugin.class);
        doReturn(true).when(plugin).isEnabled();
        // Event.callEvent uses the process-wide server, not a thread-local Mockito stub.
        serverField = Bukkit.class.getDeclaredField("server");
        serverField.setAccessible(true);
        previousServer = Bukkit.getServer();
        serverField.set(null, server);
    }

    @AfterAll
    static void restoreServer() throws Exception {
        if (serverField != null) serverField.set(null, previousServer);
    }

    @AfterEach
    void removeListeners() {
        HandlerList.unregisterAll(this.listener);
    }

    @Test
    void bothWorldsSeeNestedCancellationBeforeReturning() throws Exception {
        var calls = new ConcurrentLinkedQueue<Thread>();
        var manager = Bukkit.getPluginManager();
        manager.registerEvent(WeatherChangeEvent.class, this.listener, EventPriority.NORMAL, (listener, event) -> {
            var weather = (WeatherChangeEvent) event;
            calls.add(Thread.currentThread());
            if (weather.toWeatherState()) {
                var nested = new WeatherChangeEvent(weather.getWorld(), false, WeatherChangeEvent.Cause.PLUGIN);
                weather.setCancelled(!nested.callEvent());
            } else {
                weather.setCancelled(true);
            }
        }, plugin);
        manager.registerEvent(WeatherChangeEvent.class, this.listener, EventPriority.HIGH,
            (listener, event) -> ((WeatherChangeEvent) event).setCancelled(false), plugin, true);
        List<World> worlds = List.of(mock(World.class), mock(World.class));
        assertThrows(IllegalStateException.class, () -> new WeatherChangeEvent(worlds.getFirst(), true, WeatherChangeEvent.Cause.NATURAL).callEvent());
        onServerThread(() -> {
            var coordinator = Thread.currentThread();
            try (var pool = new ParallelWorldTicker<World>(2, work -> new TickThread.WorldTickThread(work, "event owner"))) {
                AsyncWorldTicker.tickFull(pool, worlds, world -> {
                    assertFalse(Bukkit.isPrimaryThread());
                    var event = new WeatherChangeEvent(world, true, WeatherChangeEvent.Cause.NATURAL);
                    assertFalse(event.callEvent());
                    assertTrue(event.isCancelled());
                    assertTrue(AsyncWorldTicker.full(world));
                });
            }
            assertEquals(List.of(coordinator, coordinator, coordinator, coordinator), List.copyOf(calls));
        });
    }

    @Test
    void broadcastConstructsOnCoordinatorButExplicitAsyncEventsStayOnCaller() throws Exception {
        var calls = new ConcurrentLinkedQueue<Thread>();
        var recipient = mock(CommandSender.class);
        var replacement = Component.text("changed");
        Bukkit.getPluginManager().registerEvent(BroadcastMessageEvent.class, this.listener, EventPriority.NORMAL, (listener, event) -> {
            calls.add(Thread.currentThread());
            if (!event.isAsynchronous()) {
                var broadcast = (BroadcastMessageEvent) event;
                broadcast.getRecipients().add(recipient);
                broadcast.message(replacement);
            }
        }, plugin);
        onServerThread(() -> {
            Thread coordinator = Thread.currentThread();
            var async = new BroadcastMessageEvent(true, Component.empty(), Set.of());
            assertThrows(IllegalStateException.class, async::callEvent);
            try (var pool = new ParallelWorldTicker<Object>(1, work -> new TickThread.WorldTickThread(work, "broadcast owner"))) {
                AsyncWorldTicker.tickFull(pool, List.of(new Object()), world -> {
                    assertTrue(async.callEvent());
                    assertEquals(1, Bukkit.getServer().broadcast(Component.text("original"), "test.broadcast"));
                    assertEquals(List.of(Thread.currentThread(), coordinator), List.copyOf(calls));
                });
            }
            verify(recipient).sendMessage(replacement);
        });
    }

    @Test
    void parkedWorldsCannotBeUnloadedOrReplacedByAListenerOrWorker() throws Exception {
        Server server = Bukkit.getServer();
        World world = mock(World.class);
        WorldCreator creator = mock(WorldCreator.class);
        Runnable check = () -> {
            assertThrows(IllegalStateException.class, () -> server.createWorld(creator));
            assertThrows(IllegalStateException.class, () -> server.unloadWorld(world, true));
            assertThrows(IllegalStateException.class, () -> server.unloadWorld("missing", false));
        };
        server.getPluginManager().registerEvent(WeatherChangeEvent.class, this.listener, EventPriority.NORMAL, (listener, event) -> {
            check.run();
            ((WeatherChangeEvent) event).setCancelled(true);
        }, plugin);
        onServerThread(() -> {
            try (var pool = new ParallelWorldTicker<World>(1, work -> new TickThread.WorldTickThread(work, "guard owner"))) {
                AsyncWorldTicker.tickFull(pool, List.of(world), owner -> {
                    check.run();
                    java.util.concurrent.CompletableFuture.runAsync(check).orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
                    assertFalse(new WeatherChangeEvent(owner, true, WeatherChangeEvent.Cause.NATURAL).callEvent());
                });
            }
            assertFalse(server.unloadWorld("missing", false));
        });
    }

    @Test
    void pluginEnableListenerCanReenterInstanceManager() throws Exception {
        JavaPlugin target = mock(JavaPlugin.class);
        doReturn(mock(PluginMeta.class)).when(target).getPluginMeta();
        doReturn(Logger.getAnonymousLogger()).when(target).getLogger();
        var calls = new ConcurrentLinkedQueue<Thread>();
        var manager = Bukkit.getPluginManager();
        manager.registerEvent(PluginEnableEvent.class, this.listener, EventPriority.NORMAL, (listener, event) -> {
            manager.isPluginEnabled(target); // Reacquires the lock held during enablePlugin.
            if (!event.isAsynchronous()) calls.add(Thread.currentThread());
        }, plugin);
        onServerThread(() -> {
            try (var pool = new ParallelWorldTicker<Object>(1, work -> new TickThread.WorldTickThread(work, "plugin owner"))) {
                AsyncWorldTicker.tickFull(pool, List.of(new Object()), world -> manager.enablePlugin(target));
            }
            assertEquals(List.of(Thread.currentThread()), List.copyOf(calls));
        });
    }

    @Test
    void mapInitializationListenerCanReadItsOwnMapOnCreateAndLoad() throws Exception {
        var server = mock(MinecraftServer.class);
        var storage = mock(SavedDataStorage.class);
        doReturn(storage).when(server).getDataStorage();
        var cache = new MapDataCache(server);
        var created = MapItemSavedData.createFresh(0, 0, (byte) 0, false, false, Level.OVERWORLD);
        var loaded = MapItemSavedData.createFresh(0, 0, (byte) 0, false, false, Level.OVERWORLD);
        doReturn(loaded).when(storage).get(any());
        var calls = new ConcurrentLinkedQueue<Thread>();
        Bukkit.getPluginManager().registerEvent(MapInitializeEvent.class, this.listener, EventPriority.NORMAL, (listener, event) -> {
            var view = ((MapInitializeEvent) event).getMap();
            if (!event.isAsynchronous() && cache.get(new MapId(view.getId())).mapView == view) calls.add(Thread.currentThread());
        }, plugin);
        onServerThread(() -> {
            try (var pool = new ParallelWorldTicker<Object>(1, work -> new TickThread.WorldTickThread(work, "map owner"))) {
                AsyncWorldTicker.tickFull(pool, List.of(new Object()), owner -> {
                    cache.set(new MapId(1), created);
                    assertSame(created, cache.get(new MapId(1)));
                    assertSame(loaded, cache.get(new MapId(2)));
                });
            }
            assertEquals(List.of(Thread.currentThread(), Thread.currentThread()), List.copyOf(calls));
        });
    }

    @Test
    void commandBlockCanBeCancelledBeforeCommandExecution() throws Exception {
        var level = mock(ServerLevel.class);
        doReturn(1L).when(level).getGameTime();
        doReturn(true).when(level).isCommandBlockEnabled();
        var block = mock(BaseCommandBlock.class, org.mockito.Answers.CALLS_REAL_METHODS);
        var stack = mock(CommandSourceStack.class);
        doReturn(stack).when(block).createCommandSourceStack(any(), any());
        doReturn(stack).when(stack).withCallback(any());
        doReturn(mock(CommandSender.class)).when(stack).getBukkitSender();
        block.setCommand("say test");
        var calls = new ConcurrentLinkedQueue<Thread>();
        Bukkit.getPluginManager().registerEvent(ServerCommandEvent.class, this.listener, EventPriority.NORMAL, (listener, event) -> {
            ((ServerCommandEvent) event).setCancelled(true);
            if (!event.isAsynchronous()) calls.add(Thread.currentThread());
        }, plugin);
        onServerThread(() -> {
            try (var pool = new ParallelWorldTicker<ServerLevel>(1, work -> new TickThread.WorldTickThread(work, "command owner"))) {
                AsyncWorldTicker.tickFull(pool, List.of(level), owner -> assertTrue(block.performCommand(owner)));
            }
            assertEquals(List.of(Thread.currentThread()), List.copyOf(calls));
        });
    }

    @Test
    void failedCatalystTickRestoresOuterSource() throws Exception {
        var level = mock(ServerLevel.class);
        var state = Blocks.SCULK_CATALYST.defaultBlockState();
        var catalyst = new SculkCatalystBlockEntity(BlockPos.ZERO, state);
        catalyst.getListener().getSculkSpreader().getCursors().add(new SculkSpreader.ChargeCursor(BlockPos.ZERO, 1));
        var failure = new IllegalStateException("stop catalyst");
        onServerThread(() -> {
            Thread coordinator = Thread.currentThread();
            doAnswer(call -> {
                assertSame(coordinator, Thread.currentThread());
                assertSame(BlockPos.ZERO, CraftEventFactory.sourceBlockOverride);
                throw failure;
            }).when(level).getRandom();
            var previous = CraftEventFactory.sourceBlockOverride;
            var outer = BlockPos.ZERO.above();
            try (var pool = new ParallelWorldTicker<ServerLevel>(1, work -> new TickThread.WorldTickThread(work, "sculk owner"))) {
                CraftEventFactory.sourceBlockOverride = outer;
                AsyncWorldTicker.tickFull(pool, List.of(level), owner -> assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> SculkCatalystBlockEntity.serverTick(owner, BlockPos.ZERO, state, catalyst))));
                assertSame(outer, CraftEventFactory.sourceBlockOverride);
            } finally {
                CraftEventFactory.sourceBlockOverride = previous;
            }
        });
    }

    private static void onServerThread(Runnable action) throws Exception {
        var result = new FutureTask<Void>(() -> {
            assertTrue(Bukkit.isPrimaryThread());
            action.run();
        }, null);
        var coordinator = new TickThread(result, "event coordinator");
        coordinator.setDaemon(true);
        coordinator.start();
        result.get(15, TimeUnit.SECONDS);
    }
}
