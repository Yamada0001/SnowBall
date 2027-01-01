package org.snowballmc.snowball;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluids;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.snowballmc.snowball.optimizations.BlockEntityTickersList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Suite
@SelectClasses(CombinedUpdatesTest.class)
public class CombinedUpdatesTestSuite {
}

class CombinedUpdatesTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // Bootstrap alone does not load data-pack tags. Supply the two tag results independently.
    private static BlockState state(boolean air, boolean motion, boolean noLeaves, boolean water) {
        BlockState state = mock(BlockState.class);
        when(state.isAir()).thenReturn(air);
        when(state.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP)).thenReturn(motion);
        when(state.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP_NO_LEAVES)).thenReturn(noLeaves);
        when(state.getFluidState()).thenReturn((water ? Fluids.WATER : Fluids.EMPTY).defaultFluidState());
        return state;
    }

    @Test
    void combinedScanMatchesFourIndependentUpdatesAndReadsEachDepthOnce() {
        BlockState air = state(true, false, false, false);
        BlockState stone = state(false, true, true, false);
        BlockState water = state(false, false, false, true);
        BlockState leaves = state(false, true, false, false);
        BlockState grass = state(false, false, false, false);
        int x = 15, z = 3, minY = -16;
        BlockState[] column = new BlockState[32];
        Arrays.fill(column, air);
        ChunkAccess chunk = mock(ChunkAccess.class);
        when(chunk.getMinY()).thenReturn(minY);
        when(chunk.getHeight()).thenReturn(column.length);
        when(chunk.getBlockState(any(BlockPos.class))).thenAnswer(call -> column[((BlockPos) call.getArgument(0)).getY() - minY]);
        List<Integer> reads = new ArrayList<>();
        when(chunk.getBlockState(eq(x), anyInt(), eq(z))).thenAnswer(call -> {
            int y = call.getArgument(1);
            reads.add(y);
            return column[y - minY];
        });
        var original = new EnumMap<Heightmap.Types, Heightmap>(Heightmap.Types.class);
        var combined = new EnumMap<Heightmap.Types, Heightmap>(Heightmap.Types.class);
        for (var type : Heightmap.Types.values()) {
            if (type.keepAfterWorldgen()) {
                original.put(type, new Heightmap(chunk, type));
                combined.put(type, new Heightmap(chunk, type));
            }
        }
        class Column {
            void change(int offset, BlockState next) {
                column[offset] = next;
                original.values().forEach(map -> map.update(x, minY + offset, z, next));
                reads.clear();
                Heightmap.snowball$updateCombined(combined, x, minY + offset, z, next);
                original.forEach((type, map) -> {
                    assertEquals(map.getFirstAvailable(x, z), combined.get(type).getFirstAvailable(x, z), type.name());
                    assertArrayEquals(map.getRawData(), combined.get(type).getRawData(), type.name());
                });
            }
        }
        var edits = new Column();
        edits.change(0, stone);
        edits.change(6, water);
        edits.change(9, leaves);
        edits.change(12, grass);
        edits.change(31, stone);
        edits.change(31, air);
        assertEquals(25, reads.size()); // surface at 12, floor at 9, no-leaves at 6
        for (int i = 0; i < reads.size(); i++) assertEquals(minY + 30 - i, reads.get(i).intValue());
        edits.change(1, stone);
        assertTrue(reads.isEmpty());
        var random = new Random(278);
        BlockState[] states = {air, air, stone, water, leaves, grass};
        for (int i = 0; i < 160; i++) edits.change(random.nextInt(column.length), states[random.nextInt(states.length)]);
        for (int i = column.length - 1; i >= 0; i--) edits.change(i, air);
        combined.values().forEach(map -> assertEquals(minY, map.getFirstAvailable(x, z)));
    }

    @Test
    void compactionUsesIdentityPreservesOrderAndIsolatesPasses() {
        record Ticker(int id) implements TickingBlockEntity {
            public void tick() {}
            public boolean isRemoved() { return false; }
            public BlockPos getPos() { return BlockPos.ZERO; }
            public String getType() { return "test"; }
        }
        var tickers = new BlockEntityTickersList();
        var removed = new Ticker(1);
        var equal = new Ticker(1);
        var other = new Ticker(2);
        tickers.addAll(List.of(removed, equal, other, removed, equal));
        var marks = tickers.beginRemovals();
        marks.add(removed);
        var nested = tickers.beginRemovals();
        tickers.removeMarked(nested);
        assertEquals(5, tickers.size());
        tickers.removeMarked(marks);
        assertEquals(3, tickers.size());
        assertSame(equal, tickers.get(0));
        assertSame(other, tickers.get(1));
        assertSame(equal, tickers.get(2));
        tickers.add(removed);
        var clean = tickers.beginRemovals();
        assertSame(marks, clean);
        tickers.removeMarked(clean);
        assertSame(removed, tickers.get(3));
    }

    @Test
    void realTickLoopDefersIdentityRemovalTracksSleepAndCleansWhilePaused() throws ReflectiveOperationException {
        Level level = mock(Level.class);
        TickRateManager rate = mock(TickRateManager.class);
        when(level.tickRateManager()).thenReturn(rate);
        when(rate.runsNormally()).thenReturn(true, false);
        when(level.shouldTickBlocksAt(BlockPos.ZERO)).thenReturn(true);
        when(level.getGameTime()).thenReturn(42L);
        doCallRealMethod().when(level).tickBlockEntities();
        var changing = mock(TickingBlockEntity.class);
        when(changing.isRemoved()).thenReturn(false, true);
        when(changing.getPos()).thenReturn(BlockPos.ZERO);
        var active = mock(TickingBlockEntity.class);
        when(active.getPos()).thenReturn(BlockPos.ZERO);
        var sleeper = mock(LevelChunk.RebindableTickingBlockEntityWrapper.class);
        var tickers = new BlockEntityTickersList();
        tickers.add(changing);
        tickers.add(null);
        tickers.add(sleeper);
        tickers.addAll(Collections.nCopies(7, active));
        var pending = new ArrayList<>(List.of(changing));
        for (String name : List.of("blockEntityTickers", "pendingBlockEntityTickers")) {
            var field = Level.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(level, name.equals("blockEntityTickers") ? tickers : pending);
        }
        boolean old = LeavesConfig.performance.sleepingBlockEntity;
        try {
            LeavesConfig.performance.sleepingBlockEntity = true;
            level.tickBlockEntities();
            assertTrue(pending.isEmpty());
            assertEquals(8, tickers.size());
            assertSame(sleeper, tickers.getFirst());
            assertEquals(42L, sleeper.lithium$lastTickTime);
            when(active.isRemoved()).thenReturn(true);
            level.tickBlockEntities();
            assertEquals(List.of(sleeper), tickers);
            verify(changing).tick();
            verify(active, times(7)).tick();
            verify(sleeper, never()).tick();
            verify(level).moonrise$midTickTasks();
        } finally {
            LeavesConfig.performance.sleepingBlockEntity = old;
        }
    }
}
