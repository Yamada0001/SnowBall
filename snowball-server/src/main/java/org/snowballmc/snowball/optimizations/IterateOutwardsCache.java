package org.snowballmc.snowball.optimizations;

import com.google.common.collect.AbstractIterator;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;
import net.minecraft.core.BlockPos;
import org.jspecify.annotations.Nullable;

/** Immutable relative offsets; collisions replace a slot, never an iterator's snapshot. */
public final class IterateOutwardsCache {
    @FunctionalInterface
    public interface Traversal {
        Iterable<BlockPos> iterate(BlockPos origin, int x, int y, int z, int depth);
    }

    private record Entry(int key, long[] offsets) {}

    // At most 32 * 8192 longs (2 MiB). Keep large/invalid searches on the original lazy path.
    private final AtomicReferenceArray<Entry> entries = new AtomicReferenceArray<>(32);
    private final Traversal uncached;

    public IterateOutwardsCache(final Traversal uncached) {
        this.uncached = uncached;
    }

    public Iterable<BlockPos> iterate(final BlockPos origin, final int x, final int y, final int z, final int depth) {
        if ((x | y | z | depth) < 0 || x > 16 || y > 16 || z > 16 || depth > 48) {
            return this.uncached.iterate(origin, x, y, z, depth);
        }
        final int volume = (2 * x + 1) * (2 * y + 1) * (2 * z + 1);
        if (volume > 8192) {
            return this.uncached.iterate(origin, x, y, z, depth);
        }

        // Depth distinguishes the clipped and full box even when all three reaches agree.
        final int key = x | (y << 5) | (z << 10) | (depth << 15);
        final int slot = (key * 0x9E3779B9) >>> 27;
        Entry entry = this.entries.get(slot);
        if (entry == null || entry.key != key) {
            final long[] offsets = new long[volume];
            int size = 0;
            for (final BlockPos pos : this.uncached.iterate(BlockPos.ZERO, x, y, z, depth)) {
                offsets[size++] = pos.asLong();
            }
            entry = new Entry(key, size == volume ? offsets : Arrays.copyOf(offsets, size));
            this.entries.set(slot, entry);
        }
        return translate(entry.offsets, origin.getX(), origin.getY(), origin.getZ());
    }

    private static Iterable<BlockPos> translate(final long[] offsets, final int x, final int y, final int z) {
        return () -> new AbstractIterator<BlockPos>() {
            private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            private int index;

            @Override
            protected @Nullable BlockPos computeNext() {
                if (this.index == offsets.length) {
                    return this.endOfData();
                }
                final long offset = offsets[this.index++];
                return this.cursor.set(x + BlockPos.getX(offset), y + BlockPos.getY(offset), z + BlockPos.getZ(offset));
            }
        };
    }
}
