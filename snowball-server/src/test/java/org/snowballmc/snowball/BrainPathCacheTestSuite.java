package org.snowballmc.snowball;

import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.util.Pair;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.AmphibiousNodeEvaluator;
import net.minecraft.world.level.pathfinder.FlyNodeEvaluator;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.SwimNodeEvaluator;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.snowballmc.snowball.optimizations.MaskedList;
import org.snowballmc.snowball.optimizations.NodeEvaluatorCache;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Suite
@SelectClasses(BrainPathCacheTest.class)
public class BrainPathCacheTestSuite {
}

@SuppressWarnings("deprecation")
class BrainPathCacheTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class Task implements BehaviorControl<Mob> {
        final String name;
        final List<String> calls;
        boolean running;
        Runnable start = () -> {};
        Runnable tick = () -> {};
        Runnable stop = () -> {};

        Task(String name, List<String> calls) {
            this.name = name;
            this.calls = calls;
        }

        public Behavior.Status getStatus() { return running ? Behavior.Status.RUNNING : Behavior.Status.STOPPED; }
        public Set<MemoryModuleType<?>> getRequiredMemories() { return Set.of(); }
        public String debugString() { return name; }

        public boolean tryStart(ServerLevel level, Mob mob, long time) {
            calls.add("start " + name);
            running = true;
            start.run();
            return running;
        }

        public void tickOrStop(ServerLevel level, Mob mob, long time) {
            calls.add("tick " + name);
            tick.run();
        }

        public void doStop(ServerLevel level, Mob mob, long time) {
            calls.add("stop " + name);
            running = false;
            stop.run();
        }
    }

    @Test
    void runningSnapshotMatchesOrderedMapTraversalIncludingRepeatedRegistrations() {
        var brain = new Brain<Mob>();
        var random = new Random(278);
        var tasks = IntStream.range(0, 24).mapToObj(i -> new Task("t" + i, new ArrayList<>())).toList();
        var activities = List.of(Activity.WORK, Activity.IDLE, Activity.CORE, Activity.REST);
        Map<Integer, Map<Activity, Set<Task>>> reference = new TreeMap<>();
        for (int i = 0; i < 300; i++) {
            int priority = random.nextInt(12) - 6;
            Activity activity = activities.get(random.nextInt(activities.size()));
            Task task = tasks.get(random.nextInt(tasks.size()));
            reference.computeIfAbsent(priority, k -> new HashMap<>()).computeIfAbsent(activity, k -> new LinkedHashSet<>()).add(task);
            brain.addActivity(activity, ImmutableList.of(Pair.of(priority, task)), Set.of(), Set.of());
            if (i % 10 == 9) {
                tasks.forEach(t -> t.running = random.nextBoolean());
                List<Task> expected = reference.values().stream().flatMap(groups -> groups.values().stream())
                    .flatMap(Set::stream).filter(t -> t.running).toList();
                var snapshot = brain.getRunningBehaviors();
                assertEquals(expected, snapshot);
                snapshot.clear();
                assertEquals(expected, brain.getRunningBehaviors());
            }
        }
        brain.removeAllBehaviors();
        assertTrue(brain.getRunningBehaviors().isEmpty());
    }

    @Test
    void startsCheckActivityOncePerGroupAndStatusOncePerOccurrence() {
        var brain = new Brain<Mob>();
        var calls = new ArrayList<String>();
        Task change = new Task("change", calls), peer = new Task("peer", calls), later = new Task("later", calls);
        Task retry = new Task("retry", calls);
        change.start = () -> brain.setActiveActivityIfPossible(Activity.WORK);
        retry.start = () -> retry.running = false;
        brain.addActivity(Activity.IDLE, ImmutableList.of(Pair.of(3, later), Pair.of(-1, change), Pair.of(-1, peer), Pair.of(-1, peer)), Set.of(), Set.of());
        brain.addActivity(Activity.WORK, ImmutableList.of(Pair.of(1, retry), Pair.of(2, retry), Pair.of(4, peer)), Set.of(), Set.of());
        brain.tick(mock(ServerLevel.class), mock(Mob.class));
        assertEquals(List.of("start change", "start peer", "start retry", "start retry", "tick change", "tick peer", "tick peer"), calls);
        calls.clear();
        brain.getActiveActivities().clear();
        peer.running = false;
        brain.tick(mock(ServerLevel.class), mock(Mob.class));
        assertEquals(List.of("tick change"), calls);
    }

    @Test
    void reentrantStopAndRegistrationChangesDoNotReplaceOuterSnapshot() {
        var brain = new Brain<Mob>();
        ServerLevel level = mock(ServerLevel.class);
        Mob mob = mock(Mob.class);
        when(mob.level()).thenReturn(level);
        var calls = new ArrayList<String>();
        Task a = new Task("a", calls), b = new Task("b", calls);
        brain.addActivity(Activity.IDLE, ImmutableList.of(Pair.of(1, a), Pair.of(2, b), Pair.of(3, b)), Set.of(), Set.of());
        a.tick = () -> {
            b.running = false;
            brain.stopAll(level, mob);
            assertTrue(brain.getRunningBehaviors().isEmpty());
        };
        brain.tick(level, mob);
        assertEquals(List.of("start a", "start b", "tick a", "stop a", "tick b", "tick b"), calls);
        calls.clear();
        a.running = b.running = true;
        a.stop = brain::removeAllBehaviors;
        brain.stopAll(level, mob);
        assertEquals(List.of("stop a", "stop b", "stop b"), calls);
        assertTrue(brain.getRunningBehaviors().isEmpty());
    }

    @Test
    void nativeStatusChangesPublishToTheMaskAndRebindingInvalidatesEarlierOwners() {
        var task = new net.minecraft.world.entity.ai.behavior.OneShot<Mob>() {
            @Override public boolean trigger(ServerLevel level, Mob body, long time) { return true; }
            @Override public Set<MemoryModuleType<?>> getRequiredMemories() { return Set.of(); }
        };
        var level = mock(ServerLevel.class);
        var mob = mock(Mob.class);
        var mask = new MaskedList<>(List.of(task));
        mask.trackVisibility(t -> true);
        mask.forEachVisible(t -> fail("cache miss"), t -> fail("not running"));
        task.tryStart(level, mob, 1);
        var seen = new ArrayList<BehaviorControl<? super Mob>>();
        mask.forEachVisible(t -> fail("cache miss"), t -> {
            seen.add(t);
            t.doStop(level, mob, 2);
            mask.forEachVisible(other -> fail("cache miss"), other -> fail("nested stale state"));
        });
        assertEquals(List.of(task), seen);
        var first = new Brain<Mob>();
        var second = new Brain<Mob>();
        for (var brain : List.of(first, second)) {
            brain.addActivity(Activity.IDLE, ImmutableList.of(Pair.of(1, task)), Set.of(), Set.of());
            assertTrue(brain.getRunningBehaviors().isEmpty());
        }
        task.tryStart(level, mob, 3);
        assertEquals(List.of(task), first.getRunningBehaviors());
        assertEquals(List.of(task), second.getRunningBehaviors());
        first.addActivity(Activity.WORK, ImmutableList.of(Pair.of(2, task)), Set.of(), Set.of());
        assertEquals(List.of(task, task), first.getRunningBehaviors());
        task.tickOrStop(level, mob, 4);
        assertTrue(first.getRunningBehaviors().isEmpty());
        assertTrue(second.getRunningBehaviors().isEmpty());
    }

    @Test
    void overriddenStatusGetterIsNeverFrozenByTheNativeMask() {
        var task = new net.minecraft.world.entity.ai.behavior.DoNothing(1, 1) {
            boolean live;
            @Override public Behavior.Status getStatus() { return live ? Behavior.Status.RUNNING : Behavior.Status.STOPPED; }
        };
        var brain = new Brain<Mob>();
        brain.addActivity(Activity.IDLE, ImmutableList.of(Pair.of(1, task)), Set.of(), Set.of());
        assertTrue(brain.getRunningBehaviors().isEmpty());
        task.live = true;
        assertEquals(List.of(task), brain.getRunningBehaviors());
        task.live = false;
        assertTrue(brain.getRunningBehaviors().isEmpty());
    }

    @Test
    void maskHandlesWordBoundariesNestedSelectionAndFailure() {
        var slots = IntStream.range(0, 193).boxed().toList();
        var mask = new MaskedList<>(slots);
        var seen = new ArrayList<Integer>();
        mask.forEachMatching(i -> i % 64 <= 1 || i % 64 == 63, i -> {
            if (i == 0) mask.forEachMatching(n -> false, n -> fail());
            seen.add(i);
        });
        assertEquals(List.of(0, 1, 63, 64, 65, 127, 128, 129, 191, 192), seen);
        assertThrows(IllegalStateException.class, () -> mask.forEachMatching(i -> true, i -> { throw new IllegalStateException(); }));
        seen.clear();
        mask.forEachMatching(i -> i == 64, seen::add);
        assertEquals(List.of(64), seen);
    }

    private static Mob swimmer() {
        Mob mob = mock(Mob.class);
        ServerLevel level = mock(ServerLevel.class);
        when(mob.level()).thenReturn(level);
        when(mob.blockPosition()).thenReturn(BlockPos.ZERO);
        when(mob.getBoundingBox()).thenReturn(new AABB(0, 0, 0, 1, 1, 1));
        return mob;
    }

    private static void assertReleased(NodeEvaluator evaluator) throws ReflectiveOperationException {
        for (String name : List.of("mob", "currentContext", "nodes")) {
            var field = NodeEvaluator.class.getDeclaredField(name);
            field.setAccessible(true);
            if (name.equals("nodes")) assertTrue(((Map<?, ?>) field.get(evaluator)).isEmpty());
            else assertNull(field.get(evaluator));
        }
    }

    @Test
    void actualSearchReusesScratchAcrossWorldsWithoutSharingNodesOrChangingRoutes() throws Exception {
        Mob first = swimmer(), second = swimmer();
        var water = mock(PathNavigationRegion.class);
        var dry = mock(PathNavigationRegion.class);
        var block = mock(BlockState.class);
        var fluid = mock(FluidState.class);
        when(block.getFluidState()).thenReturn(fluid);
        when(block.isPathfindable(PathComputationType.WATER)).thenReturn(true);
        when(fluid.is(FluidTags.WATER)).thenReturn(true);
        when(water.getBlockState(any(BlockPos.class))).thenReturn(block);
        when(water.getFluidState(any(BlockPos.class))).thenReturn(fluid);
        when(dry.getBlockState(any(BlockPos.class))).thenReturn(Blocks.STONE.defaultBlockState());
        var targets = Set.of(new BlockPos(2, 0, 0));
        // A custom subclass uses the original instance rather than the shared built-in slot.
        Path baseline = new PathFinder(new SwimNodeEvaluator(false) {}, 64).findPath(water, first, targets, 8, 0, 1);
        assertTrue(baseline.canReach());
        var template = new SwimNodeEvaluator(false);
        NodeEvaluatorCache.Search cached = NodeEvaluatorCache.acquire(template, water, first);
        cached.close();
        template.setCanFloat(true);
        template.setCanOpenDoors(true);
        template.setCanPassDoors(false);
        template.setCanWalkOverFences(true);
        var finder = new PathFinder(template, 64);
        var entered = new AtomicBoolean();
        finder.setCaptureDebug(() -> {
            if (entered.compareAndSet(false, true)) {
                assertEquals(1, cached.openSet.size()); // the production finder checked out this exact slot
                assertFalse(finder.findPath(dry, second, targets, 8, 0, 1).canReach());
                assertEquals(1, cached.openSet.size());
            }
            return true;
        });
        Path route = finder.findPath(water, first, targets, 8, 0, 1);
        assertTrue(entered.get());
        assertTrue(route.canReach());
        assertTrue(route.sameAs(baseline));
        assertFalse(route.debugData().openSet().isEmpty());
        assertTrue(cached.evaluator.canFloat() && cached.evaluator.canOpenDoors() && cached.evaluator.canWalkOverFences());
        assertFalse(cached.evaluator.canPassDoors());
        assertReleased(cached.evaluator);
        assertTrue(cached.openSet.isEmpty());
        for (Node neighbor : cached.neighbors) assertNull(neighbor);
        Path blocked = new PathFinder(new SwimNodeEvaluator(false), 64).findPath(dry, second, targets, 8, 0, 1);
        assertFalse(blocked.canReach());
        assertNotSame(route.getNode(0), blocked.getNode(0));
        assertTrue(route.sameAs(baseline));
        assertFalse(cached.evaluator.canFloat() || cached.evaluator.canOpenDoors() || cached.evaluator.canWalkOverFences());
        assertTrue(cached.evaluator.canPassDoors());
        assertReleased(cached.evaluator);
    }

    @Test
    void onlyExactBuiltinsShareMatchingImmutableVariants() throws Exception {
        var region = mock(PathNavigationRegion.class);
        Mob mob = swimmer();
        for (NodeEvaluator template : List.of(new WalkNodeEvaluator(), new FlyNodeEvaluator(), new SwimNodeEvaluator(false),
            new SwimNodeEvaluator(true), new AmphibiousNodeEvaluator(false), new AmphibiousNodeEvaluator(true))) {
            NodeEvaluator pooled;
            try (var search = NodeEvaluatorCache.acquire(template, region, mob)) {
                pooled = search.evaluator;
                assertNotSame(template, pooled);
                assertEquals(template.getClass(), pooled.getClass());
                if (template instanceof SwimNodeEvaluator swim) assertEquals(swim.allowBreaching(), ((SwimNodeEvaluator) pooled).allowBreaching());
                if (template instanceof AmphibiousNodeEvaluator amphibious) {
                    assertEquals(amphibious.prefersShallowSwimming(), ((AmphibiousNodeEvaluator) pooled).prefersShallowSwimming());
                }
            }
            assertReleased(pooled);
            try (var again = NodeEvaluatorCache.acquire(template, region, mob)) {
                assertSame(pooled, again.evaluator);
            }
        }
    }

    @Test
    void nullStartSearchFailureAndBrokenCallbacksReleaseReferences() throws Exception {
        var region = mock(PathNavigationRegion.class);
        var mob = swimmer();
        var custom = new SwimNodeEvaluator(false) {
            int calls;
            public Node getStart() {
                if (++calls == 1) return null;
                throw new IllegalStateException();
            }
        };
        var finder = new PathFinder(custom, 16);
        assertNull(finder.findPath(region, mob, Set.of(BlockPos.ZERO), 8, 0, 1));
        assertReleased(custom);
        assertThrows(IllegalStateException.class, () -> finder.findPath(region, mob, Set.of(BlockPos.ZERO), 8, 0, 1));
        assertReleased(custom);
        var walk = new WalkNodeEvaluator();
        var search = NodeEvaluatorCache.acquire(walk, region, mob);
        doThrow(IllegalStateException.class).when(mob).onPathfindingDone();
        assertThrows(IllegalStateException.class, search::close);
        assertReleased(search.evaluator);
        var replacement = NodeEvaluatorCache.acquire(walk, region, swimmer());
        assertNotSame(search.evaluator, replacement.evaluator);
        replacement.close();
        doThrow(IllegalStateException.class).when(mob).onPathfindingStart();
        assertThrows(IllegalStateException.class, () -> NodeEvaluatorCache.acquire(walk, region, mob));
        assertReleased(replacement.evaluator);
    }
}
