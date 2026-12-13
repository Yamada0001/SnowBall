package org.snowballmc.snowball;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.EncoderException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import net.minecraft.core.BlockPos;
import net.minecraft.network.VarInt;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.DefaultRedstoneWireEvaluator;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;
import org.junit.jupiter.api.Test;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Suite
@SelectClasses(ServerHotPathsTest.class)
public class ServerHotPathsTestSuite {
}

class ServerHotPathsTest {
    static final class Task extends Goal {
        boolean active = true;
        int starts, stops, ticks;
        Task(Flag flag, Flag... rest) { setFlags(EnumSet.of(flag, rest)); }
        public boolean canUse() { return active; }
        public void start() { starts++; }
        public void stop() { stops++; }
        public void tick() { ticks++; }
    }

    @Test
    void goalLocksRespectPriorityDisableAndRemoval() {
        GoalSelector selector = new GoalSelector();
        Task follow = new Task(Goal.Flag.MOVE, Goal.Flag.LOOK);
        Task panic = new Task(Goal.Flag.MOVE);
        panic.active = false;
        selector.addGoal(3, follow);
        selector.addGoal(1, panic);
        selector.tick();
        panic.active = true;
        selector.tick();
        assertEquals(1, follow.ticks);
        assertEquals(1, follow.stops);
        assertEquals(1, panic.ticks);
        selector.disableControlFlag(Goal.Flag.MOVE);
        selector.tick();
        assertFalse(selector.hasTasks());
        selector.removeGoal(panic);
        selector.enableControlFlag(Goal.Flag.MOVE);
        selector.tick();
        assertEquals(2, follow.starts);
        assertEquals(2, follow.ticks);
        assertEquals(1, panic.stops);
    }

    @Test
    void savedTicksPreserveOrderDuplicatesAndImmutableSnapshot() {
        var pos = new ChunkPos(-1, 0);
        var a = new SavedTick<>("a", new BlockPos(-16, 1, 15), 2, TickPriority.NORMAL);
        var b = new SavedTick<>("b", new BlockPos(-1, 1, 0), 1, TickPriority.HIGH);
        var other = new SavedTick<>("other", BlockPos.ZERO, 0, TickPriority.NORMAL);
        var input = new ArrayList<>(List.of(a, b, a));
        var result = SavedTick.filterTickListForChunk(input, pos);
        input.add(1, other);
        assertEquals(List.of(a, b, a), result);
        assertEquals(result, SavedTick.filterTickListForChunk(input, pos));
        assertThrows(UnsupportedOperationException.class, () -> result.add(b));
        assertTrue(SavedTick.filterTickListForChunk(List.of(), pos).isEmpty());
    }

    @Test
    void wireChecksStepsAboveAndBelowAndStopsAtZero() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var states = new HashMap<BlockPos, BlockState>();
        Level level = mock(Level.class);
        when(level.getBlockState(any(BlockPos.class))).thenAnswer(call -> states.getOrDefault(call.getArgument(0), Blocks.AIR.defaultBlockState()));
        var wire = (RedstoneWireBlock) Blocks.REDSTONE_WIRE;
        var evaluator = new DefaultRedstoneWireEvaluator(wire) {
            int incoming() { return getIncomingWireSignal(level, BlockPos.ZERO); }
        };
        assertEquals(0, evaluator.incoming());
        states.put(BlockPos.ZERO.east().below(), wire.defaultBlockState().setValue(RedstoneWireBlock.POWER, 9));
        assertEquals(8, evaluator.incoming());
        states.put(BlockPos.ZERO.west(), Blocks.STONE.defaultBlockState());
        states.put(BlockPos.ZERO.west().above(), wire.defaultBlockState().setValue(RedstoneWireBlock.POWER, 15));
        assertEquals(14, evaluator.incoming());
        states.put(BlockPos.ZERO.above(), Blocks.STONE.defaultBlockState());
        assertEquals(8, evaluator.incoming());
        states.put(BlockPos.ZERO.north(), wire.defaultBlockState().setValue(RedstoneWireBlock.POWER, 12));
        assertEquals(11, evaluator.incoming());
    }

    @Test
    void varIntsMatchReferenceIncludingNegativeAndShortBuffers() {
        var random = new Random(170);
        int[] edge = {0, 127, 128, 16383, 16384, 2097151, 2097152, 268435455, 268435456, -1, Integer.MIN_VALUE, Integer.MAX_VALUE};
        ByteBuf expected = Unpooled.buffer(8);
        ByteBuf actual = Unpooled.directBuffer(8);
        try {
            for (int i = 0; i < 100000; i++) {
                int value = i < edge.length ? edge[i] : random.nextInt();
                VarInt.writeSlow(expected.clear(), value);
                VarInt.write(actual.clear(), value);
                assertEquals(expected, actual);
                assertEquals(value, VarInt.read(actual));
            }
            ByteBuf shortBuffer = Unpooled.buffer(2, 2);
            try {
                assertThrows(IndexOutOfBoundsException.class, () -> VarInt.write(shortBuffer, 16384));
                assertEquals(2, shortBuffer.writerIndex());
            } finally { shortBuffer.release(); }
        } finally { expected.release(); actual.release(); }
    }

    @Test
    void framesStayOrderedAcrossLengthBoundariesAndOversizeRejection() {
        var channel = new EmbeddedChannel(new Varint21LengthFieldPrepender());
        try {
            for (int size : new int[]{1, 127, 128, 16383, 16384, 2097151, 2097152, 33}) {
                ByteBuf input = Unpooled.buffer(size + 1).writeZero(size + 1).skipBytes(1);
                input.setByte(size, 42);
                if (size == 2097152) {
                    assertThrows(EncoderException.class, () -> channel.writeOutbound(input));
                    assertNull(channel.readOutbound());
                } else {
                    assertTrue(channel.writeOutbound(input));
                    ByteBuf frame = channel.readOutbound();
                    try {
                        assertEquals(size, VarInt.read(frame));
                        assertEquals(size, frame.readableBytes());
                        assertEquals(42, frame.getByte(frame.writerIndex() - 1));
                    } finally { frame.release(); }
                }
                assertEquals(0, input.refCnt());
            }
            for (int i = 0; i < 4096; ++i) channel.writeOutbound(Unpooled.buffer(4).writeInt(i));
            for (int i = 0; i < 4096; ++i) {
                ByteBuf frame = channel.readOutbound();
                try {
                    assertEquals(4, VarInt.read(frame));
                    assertEquals(i, frame.readInt());
                    assertFalse(frame.isReadable());
                } finally { frame.release(); }
            }
            assertNull(channel.readOutbound());
        } finally { channel.finishAndReleaseAll(); }
    }
}
