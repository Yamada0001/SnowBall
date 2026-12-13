package net.minecraft.world.entity;

import com.google.common.graph.GraphBuilder;
import com.google.common.graph.MutableGraph;
import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.entrypoint.dependency.SimpleMetaDependencyTree;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.entity.ai.goal.FollowParentGoal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Suite
@SelectClasses(DenseWorldTest.class)
public class DenseWorldTestSuite {
}

class DenseWorldTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void packedWordsMatchScalarOrderCountsAndTickCoordinates() {
        var random = new Random(171);
        var states = List.of(Blocks.STONE.defaultBlockState(), Blocks.WHEAT.defaultBlockState(),
            Blocks.AIR.defaultBlockState(), Blocks.DIRT.defaultBlockState());
        assertTrue(states.get(1).isRandomlyTicking());
        for (int bits = 2; bits <= 9; bits++) {
            var palette = LinearPalette.create(bits, states);
            for (int size : new int[]{1, 17, 257, 4095, 4096}) {
                var storage = new SimpleBitStorage(bits, size);
                var expected = new LinkedHashMap<Integer, List<Short>>();
                for (int i = 0; i < size; i++) {
                    int id = i < size / 2 ? random.nextInt(4) : (i / 128) % 4;
                    storage.set(i, id);
                    expected.computeIfAbsent(id, k -> new ArrayList<>()).add((short)i);
                }
                var entries = storage.moonrise$countBlocks(palette);
                assertEquals(expected.size(), entries.size());
                int index = 0;
                for (var pair : expected.entrySet()) {
                    var actual = entries.get(index++);
                    assertSame(states.get(pair.getKey()), actual.state);
                    assertEquals(pair.getValue().size(), actual.count);
                    if (actual.state.isRandomlyTicking()) assertEquals(pair.getValue(), actual.coords);
                    else assertNull(actual.coords);
                }
            }
        }
    }

    @Test
    void crammingOnlyCountsNonPassengersAndKeepsPushOrder() {
        var animal = mock(Animal.class);
        var passenger = mock(Animal.class);
        when(passenger.isPassenger()).thenReturn(true);
        List<Entity> dense = new ArrayList<>(Collections.nCopies(4096, animal));
        assertTrue(LivingEntity.snowball$reachesCrammingLimit(dense, 24));
        verify(animal, times(24)).isPassenger();
        assertEquals(4096, dense.size());
        List<Entity> near = List.of(passenger, animal, passenger, animal);
        assertFalse(LivingEntity.snowball$reachesCrammingLimit(near, 3));
        assertTrue(LivingEntity.snowball$reachesCrammingLimit(near, 2));
    }

    @Test
    void nearAdultRulesOutFollowingButThreeBlocksIsAllowed() {
        Animal child = mock(Animal.class), adult = mock(Animal.class), farther = mock(Animal.class);
        Level level = mock(Level.class);
        when(child.getAge()).thenReturn(-5);
        when(child.level()).thenReturn(level);
        when(child.getBoundingBox()).thenReturn(new AABB(0, 0, 0, 1, 1, 1));
        doReturn(List.of(child, adult, farther)).when(level).getEntitiesOfClass(any(Class.class), any(AABB.class));
        when(child.distanceToSqr(adult)).thenReturn(8.99, 9.0);
        when(child.distanceToSqr(farther)).thenReturn(16.0);
        var goal = new FollowParentGoal(child, 1.0);
        assertFalse(goal.canUse());
        verify(farther, never()).getAge();
        assertTrue(goal.canUse());
        verify(farther).getAge();
    }

    private static PluginMeta meta(String name, String... dependencies) {
        var value = mock(PluginMeta.class);
        when(value.getName()).thenReturn(name);
        when(value.getPluginDependencies()).thenReturn(List.of(dependencies));
        return value;
    }

    @Test
    void cacheTracksAliasesCyclesRemovalAndGraphEscape() {
        var tree = new SimpleMetaDependencyTree();
        var a = meta("a", "b");
        var b = meta("b", "a", "alias");
        var c = meta("c");
        when(c.getProvidedPlugins()).thenReturn(List.of("alias"));
        tree.add(a);
        assertFalse(tree.isTransitiveDependency(a, c));
        tree.add(b);
        assertTrue(tree.isTransitiveDependency(a, c));
        assertTrue(tree.isTransitiveDependency(a, a));
        tree.remove(b);
        assertFalse(tree.isTransitiveDependency(a, c));
        var graph = tree.getGraph();
        graph.putEdge("a", "c");
        assertTrue(tree.isTransitiveDependency(a, c));
        graph.removeEdge("a", "c");
        assertFalse(tree.isTransitiveDependency(a, c));
    }

    @Test
    void externallyOwnedGraphAlwaysReflectsChanges() {
        MutableGraph<String> graph = GraphBuilder.directed().build();
        var tree = new SimpleMetaDependencyTree(graph);
        var a = meta("a");
        var b = meta("b");
        graph.putEdge("a", "b");
        assertTrue(tree.isTransitiveDependency(a, b));
        graph.removeEdge("a", "b");
        assertFalse(tree.isTransitiveDependency(a, b));
    }
}
