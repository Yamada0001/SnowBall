package org.snowballmc.snowball;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.block.state.pattern.BlockPattern;
import net.minecraft.world.level.block.state.pattern.BlockPatternBuilder;
import net.minecraft.world.level.block.state.predicate.BlockPredicate;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.snowballmc.snowball.optimizations.BlockSearch;
import org.snowballmc.snowball.optimizations.IterateOutwardsCache;
import org.snowballmc.snowball.util.BlockPatternHelper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Suite
@SelectClasses(SpatialSearchTest.class)
public class SpatialSearchTestSuite {
}

class SpatialSearchTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void allShapesFollowDistanceThenXYAndPositiveZFirst() {
        for (final BlockPos origin : List.of(BlockPos.ZERO, new BlockPos(-33554432, 2047, 33554431),
            new BlockPos(Integer.MAX_VALUE, Integer.MIN_VALUE, -17))) {
            for (final int[] reach : List.of(new int[]{0, 0, 0}, new int[]{0, 3, 1}, new int[]{4, 4, 4},
                new int[]{8, 4, 8}, new int[]{3, 0, 0}, new int[]{17, 1, 3})) {
                final int x = reach[0], y = reach[1], z = reach[2];
                assertEquals(reference(origin, x, y, z, Math.max(x, Math.max(y, z))),
                    collect(BlockPos.withinClippedManhattan(origin, x, y, z)));
                assertEquals(reference(origin, x, y, z, x + y + z),
                    collect(BlockPos.withinBoxByManhattanDistance(origin, x, y, z)));
                if (x == y && y == z) {
                    assertEquals(reference(origin, x, y, z, x), collect(BlockPos.withinManhattan(origin, x)));
                }
            }
        }
    }

    private static List<BlockPos> reference(final BlockPos origin, final int rx, final int ry, final int rz, final int depth) {
        final List<BlockPos> offsets = new ArrayList<>();
        for (int x = -rx; x <= rx; x++) {
            for (int y = -ry; y <= ry; y++) {
                for (int z = -rz; z <= rz; z++) {
                    if (Math.abs(x) + Math.abs(y) + Math.abs(z) <= depth) {
                        offsets.add(new BlockPos(x, y, z));
                    }
                }
            }
        }
        offsets.sort(Comparator.comparingInt((BlockPos p) -> Math.abs(p.getX()) + Math.abs(p.getY()) + Math.abs(p.getZ()))
            .thenComparingInt(p -> p.getX()).thenComparingInt(p -> p.getY()).thenComparingInt(p -> -p.getZ()));
        return offsets.stream().map(origin::offset).toList();
    }

    private static List<BlockPos> collect(final Iterable<BlockPos> positions) {
        final List<BlockPos> result = new ArrayList<>();
        positions.forEach(pos -> result.add(pos.immutable()));
        return result;
    }

    @Test
    void mutableOriginsAndIteratorsDoNotShareState() {
        final var origin = new BlockPos.MutableBlockPos(10, 20, 30);
        final var positions = BlockPos.withinManhattan(origin, 1);
        origin.set(40, 50, 60);
        final var a = positions.iterator();
        final var b = positions.iterator();
        final BlockPos first = a.next();
        final BlockPos other = b.next();
        assertNotSame(first, other);
        assertSame(first, a.next());
        assertEquals(new BlockPos(10, 20, 30), other);
        assertEquals(new BlockPos(9, 20, 30), first);
        a.forEachRemaining(ignored -> {});
        assertThrows(NoSuchElementException.class, a::next);
        assertEquals(reference(other, 1, 1, 1, 1), collect(positions));
    }

    @Test
    void repeatedKeysReuseOffsetsAndOversizedRangesStayLazy() {
        final AtomicInteger builds = new AtomicInteger();
        final var cache = new IterateOutwardsCache((origin, x, y, z, depth) -> {
            builds.incrementAndGet();
            return List.of(origin);
        });
        cache.iterate(BlockPos.ZERO, 8, 4, 8, 20);
        assertEquals(List.of(BlockPos.ZERO.above()), collect(cache.iterate(BlockPos.ZERO.above(), 8, 4, 8, 20)));
        assertEquals(1, builds.get());
        cache.iterate(BlockPos.ZERO, 8, 4, 8, 8);
        assertEquals(2, builds.get());
        assertEquals(BlockPos.ZERO, BlockPos.withinManhattan(BlockPos.ZERO, Integer.MAX_VALUE).iterator().next());
        assertEquals(BlockPos.ZERO, BlockPos.withinBoxByManhattanDistance(BlockPos.ZERO, 16, 16, 16).iterator().next());
    }

    @Test
    void sectionCountsRespectClosedEdgesSingleLayerAndBuildHeight() {
        final World world = new World();
        for (int x = -6; x <= 12; x++) {
            world.bedrock(x, -6, 12);
            world.bedrock(x, 6, -6);
        }
        world.bedrock(-6, 0, 0);
        world.bedrock(12, 0, 0);
        world.bedrock(0, 12, 0);
        world.bedrock(-7, 0, 0);
        world.bedrock(0, 0, 13);
        world.bedrock(0, 13, 0);
        assertTrue(world.mayMatch(false, 41));
        assertFalse(world.mayMatch(false, 42));
        assertTrue(world.mayMatch(true, 40));
        assertFalse(world.mayMatch(true, 41));
        when(world.level.getMaxY()).thenReturn(5);
        assertTrue(world.mayMatch(false, 21));
        assertFalse(world.mayMatch(false, 22));
        when(world.level.getMinY()).thenReturn(-5);
        assertTrue(world.mayMatch(false, 2));
        assertFalse(world.mayMatch(false, 3));
        verify(world.level, never()).getChunk(anyInt(), anyInt());
        verify(world.level, never()).getBlockState(any(BlockPos.class));
    }

    @Test
    void excludedSectionsAreSkippedAndThresholdStopsTheScan() {
        final World world = new World();
        final ChunkAccess first = world.level.getChunkIfLoadedImmediately(-1, -1);
        final LevelChunkSection empty = mock(LevelChunkSection.class);
        final LevelChunkSection hit = mock(LevelChunkSection.class);
        when(first.getSection(0)).thenReturn(empty);
        when(first.getSection(1)).thenReturn(hit);
        when(hit.maybeHas(any())).thenReturn(true);
        when(hit.getBlockState(10, 0, 10)).thenReturn(Blocks.BEDROCK.defaultBlockState());
        assertTrue(world.mayMatch(false, 1));
        verify(empty).maybeHas(any());
        verify(empty, never()).getBlockState(anyInt(), anyInt(), anyInt());
        verify(hit).getBlockState(10, 0, 10);
        verify(world.level, never()).getChunkIfLoadedImmediately(-1, 0);
    }

    @Test
    void negativeRotationSurvivesBothPatternSearches() {
        final World world = new World();
        assertFalse(world.mayMatch(false, 7));
        when(world.level.hasChunkAt(any(BlockPos.class))).thenReturn(true);
        when(world.level.getBlockState(any(BlockPos.class))).thenAnswer(call -> {
            final BlockPos p = call.getArgument(0);
            return world.section(p.getX(), p.getY(), p.getZ()).getBlockState(p.getX() & 15, p.getY() & 15, p.getZ() & 15);
        });
        for (int x = -6; x <= 0; x++) {
            world.bedrock(x, 0, 0);
        }
        assertNotNull(world.pattern.find(world.level, BlockPos.ZERO));
        assertTrue(world.mayMatch(false, 7));
        assertNotNull(BlockPatternHelper.partialSearchAround(world.pattern, world.level, BlockPos.ZERO));
        assertTrue(world.mayMatch(true, 7));
    }

    @Test
    void missingChunksAndCapturedBlocksFallBackWithoutLoading() {
        final Level level = mock(Level.class);
        final BlockPattern pattern = mock(BlockPattern.class);
        when(pattern.getWidth()).thenReturn(7);
        assertTrue(BlockSearch.mayMatch(level, pattern, BlockPos.ZERO, false, Blocks.BEDROCK, 41));
        verify(level).getChunkIfLoadedImmediately(-1, -1);
        verify(level, never()).getChunk(anyInt(), anyInt());
        verify(level, never()).getChunk(anyInt(), anyInt(), any(), anyBoolean());
        clearInvocations(level);
        level.captureTreeGeneration = true;
        assertTrue(BlockSearch.mayMatch(level, pattern, BlockPos.ZERO, false, Blocks.BEDROCK, 41));
        verifyNoInteractions(level);
    }

    private static final class World {
        final Level level = mock(Level.class);
        final BlockPattern pattern = BlockPatternBuilder.start().aisle("#######")
            .where('#', BlockInWorld.hasState(BlockPredicate.forBlock(Blocks.BEDROCK))).build();
        final LevelChunkSection[][][] sections = new LevelChunkSection[2][2][2];

        World() {
            when(this.level.getMinY()).thenReturn(-16);
            when(this.level.getMaxY()).thenReturn(15);
            for (int x = -1; x <= 0; x++) {
                for (int z = -1; z <= 0; z++) {
                    final ChunkAccess chunk = mock(ChunkAccess.class);
                    when(this.level.getChunkIfLoadedImmediately(x, z)).thenReturn(chunk);
                    for (int y = -1; y <= 0; y++) {
                        final var states = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY), null);
                        final var section = new LevelChunkSection(states, null);
                        this.sections[x + 1][y + 1][z + 1] = section;
                        when(chunk.getSectionIndexFromSectionY(y)).thenReturn(y + 1);
                        when(chunk.getSection(y + 1)).thenReturn(section);
                    }
                }
            }
        }

        LevelChunkSection section(final int x, final int y, final int z) {
            return this.sections[(x >> 4) + 1][(y >> 4) + 1][(z >> 4) + 1];
        }

        void bedrock(final int x, final int y, final int z) {
            this.section(x, y, z).setBlockState(x & 15, y & 15, z & 15, Blocks.BEDROCK.defaultBlockState());
        }

        boolean mayMatch(final boolean partial, final int count) {
            return BlockSearch.mayMatch(this.level, this.pattern, BlockPos.ZERO, partial, Blocks.BEDROCK, count);
        }
    }
}
