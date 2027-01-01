package org.snowballmc.snowball.optimizations;

import it.unimi.dsi.fastutil.HashCommon;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.IdMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.world.level.chunk.MissingPaletteEntryException;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PaletteResize;

/** Local block-state palette. The hash index stores only IDs; keys live in the ordered palette itself. */
public final class CompactHashPalette<T> implements Palette<T> {
    private final int bits;
    private final T[] entries;
    private final short[] slots;
    private int size;

    @SuppressWarnings("unchecked")
    private CompactHashPalette(final int bits, final List<T> values) {
        if (bits < 4 || bits > 8 || values.size() > (1 << bits)) {
            throw new IllegalArgumentException("Invalid local palette: " + bits + " bits, " + values.size() + " entries");
        }
        this.bits = bits;
        this.entries = (T[]) new Object[1 << bits];
        // Never rehash: section readers can still be using the old palette during a resize.
        this.slots = new short[this.entries.length * 2];
        for (final T value : values) {
            this.append(value, this.findSlot(value));
        }
    }

    private CompactHashPalette(final CompactHashPalette<T> source) {
        this.bits = source.bits;
        this.entries = source.entries.clone();
        this.slots = source.slots.clone();
        this.size = source.size;
    }

    public static <T> CompactHashPalette<T> create(final int bits, final List<T> values) {
        return new CompactHashPalette<>(bits, values);
    }

    private int findSlot(final T value) {
        final int mask = this.slots.length - 1;
        int slot = HashCommon.mix(System.identityHashCode(value)) & mask;
        int encoded;
        while ((encoded = this.slots[slot]) != 0 && this.entries[encoded - 1] != value) {
            slot = (slot + 1) & mask;
        }
        return slot;
    }

    private int append(final T value, final int slot) {
        final int id = this.size;
        this.entries[id] = value;
        // Preserve duplicate IDs on load, but resolve lookups to the first ID like Moonrise.
        if (this.slots[slot] == 0) {
            this.slots[slot] = (short) (id + 1);
        }
        this.size = id + 1;
        return id;
    }

    @Override
    public int idFor(final T value, final PaletteResize<T> resizeHandler) {
        final int slot = this.findSlot(value);
        final int encoded = this.slots[slot];
        if (encoded != 0) {
            return encoded - 1;
        }
        if (this.size == this.entries.length) {
            return resizeHandler.onResize(this.bits + 1, value);
        }
        return this.append(value, slot);
    }

    @Override
    public T valueFor(final int index) {
        if (index >= 0 && index < this.size) {
            return this.entries[index];
        }
        throw new MissingPaletteEntryException(index);
    }

    @Override
    public boolean maybeHas(final Predicate<T> predicate) {
        for (int i = 0; i < this.size; ++i) {
            if (predicate.test(this.entries[i])) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void read(final FriendlyByteBuf buffer, final IdMap<T> globalMap) {
        final int count = buffer.readVarInt();
        if (count < 0 || count > this.entries.length) {
            throw new IllegalArgumentException("Invalid local palette size: " + count);
        }
        Arrays.fill(this.entries, 0, this.size, null);
        Arrays.fill(this.slots, (short) 0);
        this.size = 0;
        for (int i = 0; i < count; ++i) {
            final T value = globalMap.byIdOrThrow(buffer.readVarInt());
            this.append(value, this.findSlot(value));
        }
    }

    @Override
    public void write(final FriendlyByteBuf buffer, final IdMap<T> globalMap) {
        final int count = this.size;
        buffer.writeVarInt(count);
        for (int i = 0; i < count; ++i) {
            buffer.writeVarInt(globalMap.getIdOrThrow(this.entries[i]));
        }
    }

    @Override
    public int getSerializedSize(final IdMap<T> globalMap) {
        final int count = this.size;
        int bytes = VarInt.getByteSize(count);
        for (int i = 0; i < count; ++i) {
            bytes += VarInt.getByteSize(globalMap.getIdOrThrow(this.entries[i]));
        }
        return bytes;
    }

    @Override
    public int getSize() {
        return this.size;
    }

    @Override
    public CompactHashPalette<T> copy() {
        return new CompactHashPalette<>(this);
    }
}
