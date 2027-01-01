package org.snowballmc.snowball.experimental.world;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** OpenUniverseSpigot 6eb7d87 world rounds, adapted for Paper with repeated synchronous handoffs. */
public final class AsyncWorldTicker {
    private static final ThreadLocal<Slot> CURRENT = new ThreadLocal<>();

    private AsyncWorldTicker() {}

    private static final ThreadLocal<Boolean> COORDINATING = new ThreadLocal<>();
    private static final java.util.concurrent.atomic.AtomicInteger FULL_ROUNDS = new java.util.concurrent.atomic.AtomicInteger();

    /** Lifecycle guards also run on non-participating threads, which have no owner slot. */
    public static boolean inFullRound() { return FULL_ROUNDS.get() != 0; }

    public static boolean isCoordinating() { return COORDINATING.get() != null; }

    public static boolean full(Object world) {
        Slot slot = CURRENT.get();
        return slot != null && slot.gate != null && slot.world == world && ParallelWorldTicker.owns(world);
    }

    public static boolean isFullWorker() {
        Slot slot = CURRENT.get();
        return slot != null && slot.gate != null && ParallelWorldTicker.owns(slot.world);
    }

    /** Bounded batches: a queued world must never be needed to unblock a running one. */
    public static <W> void tickFull(ParallelWorldTicker<W> pool, List<? extends W> worlds, Consumer<? super W> tick) {
        if (isCoordinating() || CURRENT.get() != null) throw new IllegalStateException("Nested world round");
        COORDINATING.set(true);
        FULL_ROUNDS.incrementAndGet();
        try {
            dispatch(pool, worlds, tick, true);
        } finally {
            FULL_ROUNDS.decrementAndGet();
            COORDINATING.remove();
        }
    }

    public static void checkpoint() {
        Slot slot = CURRENT.get();
        if (slot != null && slot.gate != null && slot.gate.requested) slot.gate.park(slot, null);
    }

    public static void run(Runnable action) {
        call(() -> { action.run(); return null; });
    }

    public static <T> T call(java.util.function.Supplier<T> action) {
        Objects.requireNonNull(action);
        Slot slot = CURRENT.get();
        if (slot == null || slot.gate == null) return action.get();
        Request<T> request = new Request<>(action);
        slot.gate.park(slot, request);
        if (request.failure != null) return AsyncWorldTicker.<RuntimeException, T>rethrow(request.failure);
        return request.value;
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable, T> T rethrow(Throwable failure) throws E { throw (E) failure; }

    private static final class Request<T> {
        final java.util.function.Supplier<T> action;
        T value;
        Throwable failure;
        Request(java.util.function.Supplier<T> action) { this.action = action; }
        void invoke() {
            try { value = action.get(); }
            catch (Throwable t) { failure = t; }
        }
    }

    // The monitor publishes world state in both directions. Never call into plugins under it.
    private static final class Gate {
        private volatile boolean requested;
        private int generation, parked, finished;

        synchronized void finish() {
            ++finished;
            notifyAll();
        }

        synchronized void park(Slot slot, Request<?> request) {
            if (request == null && !requested) return;
            int phase = generation;
            slot.request = request;
            requested = true;
            ++parked;
            notifyAll();
            boolean interrupted = false;
            while (phase == generation) {
                try { wait(); } catch (InterruptedException ignored) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }

        void coordinate(List<Slot> slots, int accepted) {
            boolean interrupted = false;
            try {
                for (;;) {
                    synchronized (this) {
                        while (finished + parked < accepted) {
                            try { wait(); } catch (InterruptedException ignored) { interrupted = true; }
                        }
                        if (finished == accepted) return;
                    }
                    // Every accepted owner is quiescent, including those which failed early.
                    for (int i = 0; i < accepted; ++i) {
                        Slot slot = slots.get(i);
                        if (slot.request != null) slot.request.invoke();
                        slot.request = null;
                    }
                    synchronized (this) {
                        requested = false;
                        parked = 0;
                        ++generation;
                        notifyAll();
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    public static <W> void tick(ParallelWorldTicker<W> pool, List<? extends W> worlds, Consumer<? super W> tick) {
        dispatch(pool, worlds, tick, false);
    }

    private static <W> void dispatch(ParallelWorldTicker<W> pool, List<? extends W> worlds, Consumer<? super W> tick, boolean full) {
        List<? extends W> snapshot = List.copyOf(worlds);
        Objects.requireNonNull(tick);
        var seen = new IdentityHashMap<W, Boolean>();
        for (W world : snapshot) {
            if (seen.put(world, Boolean.TRUE) != null) throw new IllegalArgumentException("Duplicate world in tick round");
        }
        // Never park more jobs than the executor can start. No world waits for a queued peer.
        if (snapshot.isEmpty()) {
            pool.tick(snapshot, tick);
            return;
        }
        int width = pool.parallelism();
        for (int start = 0; start < snapshot.size(); start += width) {
            var batch = snapshot.subList(start, Math.min(snapshot.size(), start + width));
            var slots = new ArrayList<Slot>(batch.size());
            Gate gate = full ? new Gate() : null;
            for (W world : batch) slots.add(new Slot(world, gate));
            pool.tick(batch, tick, slots);
        }
    }

    public static boolean active(Object world) {
        Slot slot = CURRENT.get();
        return slot != null && slot.gate == null && slot.world == world && ParallelWorldTicker.owns(world);
    }

    /** All owners must be parked before the first callback can touch another world. */
    public static void onCoordinator(Object world, Runnable action) {
        if (!active(world)) throw new IllegalStateException("Not this world's tick owner");
        Slot slot = CURRENT.get();
        if (!slot.ready.complete(Objects.requireNonNull(action))) throw new IllegalStateException("Duplicate handoff");
        if (!slot.resume.join()) throw new RoundAborted();
    }

    private static final class RoundAborted extends RuntimeException {
        private RoundAborted() { super(null, null, false, false); }
    }

    static final class Slot {
        private final Object world;
        private final CompletableFuture<Runnable> ready = new CompletableFuture<>();
        private final CompletableFuture<Boolean> resume = new CompletableFuture<>();

        private final Gate gate;
        private Request<?> request;

        Slot(Object world, Gate gate) { this.world = world; this.gate = gate; }

        <W> void run(W owner, Consumer<? super W> tick) {
            CURRENT.set(this);
            try {
                tick.accept(owner);
                ready.complete(null); // A completely isolated world did not require a handoff.
            } catch (RoundAborted ignored) {
                // The coordinator already recorded the cause. Do not obscure it with peer failures.
            } catch (Throwable failure) {
                ready.completeExceptionally(failure);
                throw failure;
            } finally {
                CURRENT.remove();
                if (gate != null) gate.finish();
            }
        }
    }

    static void rendezvous(List<Slot> slots, int accepted, List<Throwable> failures) {
        if (!slots.isEmpty() && slots.getFirst().gate != null) {
            slots.getFirst().gate.coordinate(slots, accepted);
            return;
        }
        Throwable abort = failures.isEmpty() ? null : failures.getFirst();
        try {
            if (abort == null) {
                for (Slot slot : slots) {
                    try {
                        slot.ready.join();
                    } catch (java.util.concurrent.CompletionException failedOwner) {
                        abort = failedOwner;
                        return; // Future.get propagates the original owner failure after draining every job.
                    }
                }
                for (Slot slot : slots) {
                    Runnable action = slot.ready.join();
                    if (action != null) action.run();
                }
            }
        } catch (Throwable failure) {
            abort = failure;
            failures.add(failure);
        } finally {
            for (int i = 0; i < accepted; ++i) {
                slots.get(i).resume.complete(abort == null);
            }
        }
    }
}
