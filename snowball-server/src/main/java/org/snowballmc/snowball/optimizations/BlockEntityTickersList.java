package org.snowballmc.snowball.optimizations;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import net.minecraft.world.level.block.entity.TickingBlockEntity;

/** Deferred, stable ticker removal. A single marked identity removes every occurrence (MC-117075). */
public final class BlockEntityTickersList extends ArrayList<TickingBlockEntity> {
    private ReferenceOpenHashSet<TickingBlockEntity> spare;

    public ReferenceOpenHashSet<TickingBlockEntity> beginRemovals() {
        // Keep marks local to the pass: a nested or aborted tick must not leak them into another pass.
        final ReferenceOpenHashSet<TickingBlockEntity> marks = this.spare;
        this.spare = null;
        return marks == null ? new ReferenceOpenHashSet<>() : marks;
    }

    public void removeMarked(final ReferenceOpenHashSet<TickingBlockEntity> marks) {
        if (!marks.isEmpty()) {
            // ArrayList compacts in place and clears the tail. Indices alone miss earlier duplicates.
            super.removeAll(marks);
            marks.clear();
        }
        this.spare = marks;
    }
}
