package org.snowballmc.snowball.optimizations;

import java.util.BitSet;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/** Fixed ordered slots, including duplicates, with an owner-thread scratch mask. */
public final class MaskedList<E> {
    private final List<E> elements;
    private @Nullable BitSet spare;
    private @Nullable Visibility visibility;

    public interface Tracked {
        void snowball$track(Visibility mask, int slot);
    }

    /** No reference back to tasks or the brain: sharing a task cannot retain its old owner. */
    public static final class Visibility {
        private final BitSet running;
        private boolean valid = true;

        private Visibility(int size) { this.running = new BitSet(size); }

        public void set(int slot, boolean running) { this.running.set(slot, running); }
        public void invalidate() { this.valid = false; }
    }

    public MaskedList(final List<E> elements) {
        this.elements = List.copyOf(elements);
        this.spare = new BitSet(elements.size());
    }

    /** Shared/duplicate registrations invalidate the earlier binding and use live status reads. */
    public void trackVisibility(final Predicate<? super E> supported) {
        this.visibility = null;
        if (this.elements.isEmpty()) return;
        for (E element : this.elements) {
            if (!(element instanceof Tracked) || !supported.test(element)) return;
        }
        Visibility mask = new Visibility(this.elements.size());
        for (int i = 0; i < this.elements.size(); ++i) {
            ((Tracked) this.elements.get(i)).snowball$track(mask, i);
        }
        this.visibility = mask;
    }

    /** Access an unfiltered registration by its original index. */
    public E get(final int index) {
        return this.elements.get(index);
    }

    /** Finish selecting before invoking any action. Nested selections must not overwrite the outer snapshot. */
    public void forEachMatching(final Predicate<? super E> select, final Consumer<? super E> action) {
        this.forEach(select, action, null);
    }

    public void forEachVisible(final Predicate<? super E> fallback, final Consumer<? super E> action) {
        this.forEach(fallback, action, this.visibility);
    }

    private void forEach(final Predicate<? super E> select, final Consumer<? super E> action, final @Nullable Visibility live) {
        final BitSet mask = this.spare == null ? new BitSet(this.elements.size()) : this.spare;
        this.spare = null;
        try {
            mask.clear();
            if (live != null && live.valid) {
                mask.or(live.running);
            } else {
                for (int i = 0; i < this.elements.size(); i++) {
                    if (select.test(this.elements.get(i))) mask.set(i);
                }
            }
            for (int i = mask.nextSetBit(0); i >= 0; i = mask.nextSetBit(i + 1)) {
                action.accept(this.elements.get(i));
            }
        } finally {
            this.spare = mask;
        }
    }
}
