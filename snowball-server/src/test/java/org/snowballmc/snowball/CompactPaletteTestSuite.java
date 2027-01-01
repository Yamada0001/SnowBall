package org.snowballmc.snowball;

import ca.spottedleaf.moonrise.patches.fast_palette.FastHashMapPalette;
import io.netty.buffer.Unpooled;
import java.util.List;
import net.minecraft.core.IdMapper;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.MissingPaletteEntryException;
import net.minecraft.world.level.chunk.PaletteResize;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.Test;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.snowballmc.snowball.optimizations.CompactHashPalette;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Suite
@SelectClasses(CompactPaletteTest.class)
public class CompactPaletteTestSuite {
}

class CompactPaletteTest {
    private record State(int value) {}

    private static final PaletteResize<State> NO_RESIZE = PaletteResize.noResizeExpected();

    @Test
    void fullPalettesUseIdentityAndResizeWithoutChangingTheOldPalette() {
        for (int bits = 4; bits <= 8; ++bits) {
            final int capacity = 1 << bits;
            final var palette = CompactHashPalette.<State>create(bits, List.of());
            final State[] states = new State[capacity];
            for (int id = 0; id < capacity; ++id) {
                states[id] = new State(0); // Equal, never identical.
                assertEquals(id, palette.idFor(states[id], NO_RESIZE));
            }
            final State extra = new State(0);
            final int nextBits = bits + 1;
            assertEquals(73, palette.idFor(extra, (requestedBits, value) -> {
                assertEquals(nextBits, requestedBits);
                assertSame(extra, value);
                return 73;
            }));
            assertThrows(IllegalArgumentException.class, () -> palette.idFor(extra, NO_RESIZE));
            assertEquals(capacity, palette.getSize());
            assertFalse(palette.maybeHas(value -> value == extra));
            assertThrows(MissingPaletteEntryException.class, () -> palette.valueFor(-1));
            assertThrows(MissingPaletteEntryException.class, () -> palette.valueFor(capacity));
            for (int id = 0; id < capacity; ++id) {
                assertEquals(id, palette.idFor(states[id], NO_RESIZE));
                assertSame(states[id], palette.valueFor(id));
            }
        }
    }

    @Test
    void duplicateIdsAndWireBytesMatchMoonriseEvenWhenReusingAPalette() {
        final var ids = new IdMapper<State>();
        final State a = new State(1);
        final State b = new State(1);
        final State stale = new State(2);
        ids.addMapping(a, 127);
        ids.addMapping(b, 16384);
        final List<State> entries = List.of(a, b, b, a, a, b, a);
        final var reference = FastHashMapPalette.create(4, entries);
        final var compact = CompactHashPalette.create(4, entries);
        final var expected = new FriendlyByteBuf(Unpooled.buffer());
        final var actual = new FriendlyByteBuf(Unpooled.buffer());
        try {
            reference.write(expected, ids);
            compact.write(actual, ids);
            assertEquals(expected, actual);
            assertEquals(expected.readableBytes(), compact.getSerializedSize(ids));
            assertEquals(reference.idFor(a, NO_RESIZE), compact.idFor(a, NO_RESIZE));
            final var reused = CompactHashPalette.create(4, List.of(stale));
            reused.read(expected, ids);
            assertFalse(expected.isReadable());
            assertEquals(entries.size(), reused.getSize());
            assertEquals(0, reused.idFor(a, NO_RESIZE));
            assertEquals(1, reused.idFor(b, NO_RESIZE));
            for (int id = 0; id < entries.size(); ++id) {
                assertSame(entries.get(id), reused.valueFor(id));
            }
            final var copy = reused.copy();
            assertEquals(entries.size(), reused.idFor(stale, NO_RESIZE));
            assertFalse(copy.maybeHas(value -> value == stale));
            final State other = new State(3);
            assertEquals(entries.size(), copy.idFor(other, NO_RESIZE));
            assertSame(stale, reused.valueFor(entries.size()));
            assertSame(other, copy.valueFor(entries.size()));
        } finally {
            actual.release();
            expected.release();
        }
    }

    @Test
    void realContainerResizesAndRoundTripsThroughBothStoragePaths() {
        final var ids = new IdMapper<State>();
        for (int i = 0; i < 300; ++i) {
            ids.add(new State(i));
        }
        final var strategy = Strategy.createForBlockStates(ids);
        final var blocks = new PalettedContainer<>(ids.byIdOrThrow(0), strategy, null);
        assertInstanceOf(FastHashMapPalette.class, blocks.data.palette());
        final boolean original = LeavesConfig.performance.fasterChunkSerialization;
        try {
            for (int i = 1; i <= 256; ++i) {
                blocks.set(i, ids.byIdOrThrow(i));
                if (i == 1) {
                    assertInstanceOf(FastHashMapPalette.class, blocks.data.palette());
                }
                if (i == 4 || i == 16 || i == 32 || i == 64 || i == 128 || i == 256) {
                    if (i >= 16 && i < 256) {
                        assertInstanceOf(CompactHashPalette.class, blocks.data.palette());
                    }
                    for (final boolean fast : new boolean[]{false, true}) {
                        LeavesConfig.performance.fasterChunkSerialization = fast;
                        final var restored = PalettedContainer.unpack(strategy, blocks.pack(strategy), ids.byIdOrThrow(0), null).getOrThrow();
                        if (i < 256) {
                            assertInstanceOf(CompactHashPalette.class, restored.data.palette());
                        }
                        for (int j = 0; j < strategy.entryCount(); ++j) {
                            assertSame(ids.byIdOrThrow(j <= i ? j : 0), restored.get(j));
                        }
                    }
                }
            }
            assertInstanceOf(GlobalPalette.class, blocks.data.palette());
        } finally {
            LeavesConfig.performance.fasterChunkSerialization = original;
        }
    }

    @Test
    void packetReadUsesCompactFourBitPaletteAndRetainsIndependentStorage() {
        final var ids = new IdMapper<State>();
        for (int i = 0; i < 16; ++i) {
            ids.add(new State(i));
        }
        final State initial = ids.byIdOrThrow(0);
        final var strategy = Strategy.createForBlockStates(ids);
        final var source = new PalettedContainer<>(initial, strategy, null);
        source.set(1, ids.byIdOrThrow(1));
        final var packet = new FriendlyByteBuf(Unpooled.buffer());
        try {
            source.write(packet, null, 0);
            assertEquals(source.getSerializedSize(), packet.readableBytes());
            final var read = new PalettedContainer<>(initial, strategy, null);
            read.read(packet);
            assertFalse(packet.isReadable());
            assertInstanceOf(CompactHashPalette.class, read.data.palette());
            final var copy = read.copy();
            assertSame(ids.byIdOrThrow(1), read.getAndSet(1, 0, 0, ids.byIdOrThrow(2)));
            assertSame(ids.byIdOrThrow(1), copy.get(1));
            assertTrue(read.maybeHas(value -> value == ids.byIdOrThrow(2)));
            assertEquals(2, copy.data.palette().getSize());
        } finally {
            packet.release();
        }
        final var biomes = new PalettedContainer<>(initial, Strategy.createForBiomes(ids), null);
        for (int i = 1; i < 8; ++i) {
            biomes.set(i, ids.byIdOrThrow(i));
            assertInstanceOf(FastHashMapPalette.class, biomes.data.palette());
        }
    }
}
