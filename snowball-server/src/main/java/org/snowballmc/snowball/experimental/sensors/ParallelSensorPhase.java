package org.snowballmc.snowball.experimental.sensors;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.function.ToDoubleFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.snowballmc.snowball.experimental.ExperimentalConfig;
import org.snowballmc.snowball.experimental.SensorAffinity;

/** One server's bounded executor for detached sensor work. Never submits live world state. */
public final class ParallelSensorPhase implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(ParallelSensorPhase.class);
    static final int MIN_CANDIDATES = 32;
    static final int MIN_PARALLEL = 2048;
    private static final int INDEX_BITS = 12;
    static final int MAX_CANDIDATES = 1 << INDEX_BITS;
    private static final int INDEX_MASK = MAX_CANDIDATES - 1;
    private static final long PREFIX_MASK = ~(long) INDEX_MASK;
    private static final long MAX_WAIT_NANOS = TimeUnit.MICROSECONDS.toNanos(250);
    private final IntFunction<ThreadPoolExecutor> poolFactory;
    private final long waitNanos;
    private final AtomicBoolean failureLogged = new AtomicBoolean();
    private volatile ThreadPoolExecutor pool;
    private volatile boolean closed;

    public ParallelSensorPhase() {
        this(ParallelSensorPhase::createPool, MAX_WAIT_NANOS);
    }

    ParallelSensorPhase(final IntFunction<ThreadPoolExecutor> poolFactory, final long waitNanos) {
        this.poolFactory = poolFactory;
        this.waitNanos = waitNanos;
    }

    static boolean supportsSize(final int size) {
        return size >= MIN_CANDIDATES && size <= MAX_CANDIDATES;
    }

    /** Sorts the owner's list on success. On fallback it leaves the list untouched. */
    <T> boolean trySort(final List<T> candidates, final ToDoubleFunction<? super T> ownerDistance, final int maxThreads) {
        final int size = candidates.size();
        if (maxThreads <= 0 || !supportsSize(size) || this.closed || Thread.currentThread().isInterrupted()) {
            return false;
        }

        // Capture once on the owner. Neither candidates nor ownerDistance is reachable from a worker.
        final long[] keys = new long[size];
        boolean ordered = true;
        long previous = Long.MIN_VALUE;
        for (int i = 0; i < size; i++) {
            // Canonical NaNs and flipped negative magnitudes give signed longs Double.compare's order.
            final long bits = Double.doubleToLongBits(ownerDistance.applyAsDouble(candidates.get(i)));
            final long key = bits ^ ((bits >> 63) & Long.MAX_VALUE);
            ordered &= previous <= key;
            keys[i] = previous = key;
        }
        if (ordered) {
            return !this.closed && !Thread.currentThread().isInterrupted();
        }

        final long[] order = new long[size];
        final int middle = size < MIN_PARALLEL ? size : size / 2;
        if (middle == size) {
            sortRange(keys, order, 0, size);
        } else if (!this.sortHalves(keys, order, middle, maxThreads)) {
            return false;
        }
        if (this.closed || Thread.currentThread().isInterrupted()) {
            return false;
        }
        // Resolve indices and publish only on the owner after both partitions succeeded.
        final List<T> original = new ArrayList<>(candidates);
        int left = 0;
        int right = middle;
        for (int i = 0; i < size; i++) {
            final boolean takeLeft = right == size || left < middle
                && keys[index(order[left])] <= keys[index(order[right])];
            candidates.set(i, original.get(index(order[takeLeft ? left++ : right++])));
        }
        return true;
    }

    private boolean sortHalves(final long[] keys, final long[] order, final int middle, final int maxThreads) {
        final ThreadPoolExecutor executor;
        final Future<?> right;
        try {
            executor = this.pool(maxThreads);
            if (executor == null) {
                return false;
            }
            // Disjoint writes; Future.get publishes the right half before the owner merges it.
            right = executor.submit(() -> {
                sortRange(keys, order, middle, keys.length);
                return null;
            });
        } catch (RejectedExecutionException ignored) {
            return false;
        } catch (RuntimeException failure) {
            this.logFailure(failure);
            return false;
        }

        try {
            sortRange(keys, order, 0, middle);
            right.get(this.waitNanos, TimeUnit.NANOSECONDS);
            return true;
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            return false;
        } catch (TimeoutException | CancellationException ignored) {
            return false;
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Error error && (error instanceof VirtualMachineError || error instanceof ThreadDeath)) {
                throw error;
            }
            this.logFailure(failure.getCause());
            return false;
        } finally {
            if (!right.isDone() || right.isCancelled()) {
                right.cancel(true);
                if (right instanceof Runnable queued) {
                    executor.remove(queued);
                }
            }
        }
    }

    private void logFailure(final Throwable failure) {
        if (this.failureLogged.compareAndSet(false, true)) {
            LOGGER.warn("Parallel sensor distance sort failed; sorting on the owner thread instead", failure);
        }
    }

    private ThreadPoolExecutor pool(final int maxThreads) {
        final ThreadPoolExecutor existing = this.pool;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (this.closed) {
                return null;
            }
            if (this.pool == null) {
                this.pool = this.poolFactory.apply(maxThreads);
            }
            return this.pool;
        }
    }

    static ThreadPoolExecutor createPool(final int maxThreads) {
        return createPool(maxThreads, () -> SensorAffinity.bindCurrentThread(ExperimentalConfig.current().sensors().affinity()));
    }

    static ThreadPoolExecutor createPool(final int maxThreads, final Runnable onStart) {
        final AtomicInteger ids = new AtomicInteger();
        final AtomicBoolean bindingFailureLogged = new AtomicBoolean();
        // No backlog: a result is only useful to the sensor currently in progress.
        // Zero core threads lets the handoff reuse idle workers without eagerly growing to maxThreads.
        return new ThreadPoolExecutor(0, maxThreads, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false)
                .name("Snowball Sensor Sort #" + ids.incrementAndGet()).unstarted(() -> {
                    try {
                        onStart.run();
                    } catch (RuntimeException | LinkageError failure) {
                        // Never abandon the pool's Worker before it enters runWorker.
                        if (bindingFailureLogged.compareAndSet(false, true)) {
                            LOGGER.warn("Sensor worker affinity unavailable; continuing without binding", failure);
                        }
                    }
                    task.run();
                }));
    }

    @Override
    public synchronized void close() {
        if (!this.closed) {
            this.closed = true;
            if (this.pool != null) {
                for (final Runnable waiting : this.pool.shutdownNow()) {
                    if (waiting instanceof Future<?> future) {
                        future.cancel(false);
                    }
                }
            }
        }
    }

    private static int index(final long entry) {
        return (int) entry & INDEX_MASK;
    }

    private static void sortRange(final long[] keys, final long[] order, final int start, final int end) {
        // Sort the high 52 bits with the encounter index as a stable tie breaker.
        for (int i = start; i < end; i++) {
            order[i] = (keys[i] & PREFIX_MASK) | i;
        }
        Arrays.sort(order, start, end);
        // A shared prefix can hide different low bits. Refine only inverted runs, still breaking
        // ties by encounter index. No precision loss or quadratic scan on dense, near-equal keys.
        for (int i = start + 1; i < end; i++) {
            if (keys[index(order[i - 1])] > keys[index(order[i])]) {
                final long prefix = order[i] & PREFIX_MASK;
                int first = i - 1;
                while (first > start && (keys[index(order[first - 1])] & PREFIX_MASK) == prefix) {
                    first--;
                }
                while (i + 1 < end && (order[i + 1] & PREFIX_MASK) == prefix) {
                    i++;
                }
                for (int j = first; j <= i; j++) {
                    final int id = index(order[j]);
                    order[j] = ((keys[id] & INDEX_MASK) << INDEX_BITS) | id;
                }
                Arrays.sort(order, first, i + 1);
            }
        }
    }
}
