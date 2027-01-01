package org.snowballmc.snowball.experimental.world;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class ActiveBarrierTestSuite {
    @Test
    void manyBatchesAndRepeatedCallsPublishEveryOwnerBeforeCallbacks() {
        var primary = Thread.currentThread();
        var worlds = IntStream.range(0, 35).mapToObj(i -> new Object()).toList();
        var busy = new AtomicInteger();
        var callbacks = new AtomicInteger();
        try (var pool = new ParallelWorldTicker<Object>(3, Thread::new)) {
            AsyncWorldTicker.tickFull(pool, worlds, world -> {
                assertTrue(AsyncWorldTicker.full(world));
                assertFalse(AsyncWorldTicker.isCoordinating());
                for (int i = 0; i < 40; i++) {
                    busy.incrementAndGet();
                    Thread.yield();
                    busy.decrementAndGet();
                    if (i % 3 == 0) AsyncWorldTicker.checkpoint();
                    assertSame(world, AsyncWorldTicker.call(() -> {
                        assertSame(primary, Thread.currentThread());
                        assertTrue(AsyncWorldTicker.isCoordinating());
                        assertEquals(0, busy.get());
                        callbacks.incrementAndGet();
                        return world;
                    }));
                }
            });
            assertEquals(1400, callbacks.get());
            assertFalse(AsyncWorldTicker.isCoordinating());
            assertThrows(IllegalArgumentException.class, () -> AsyncWorldTicker.tickFull(pool, List.of(worlds.getFirst(), worlds.getFirst()), w -> fail()));
        }
    }

    @Test
    void checkpointOnlyPeerMustParkAndNestedRoundCannotReenter() throws Exception {
        Object first = new Object(), second = new Object();
        var ready = new CountDownLatch(1);
        var answered = new CountDownLatch(1);
        var original = new IllegalArgumentException("callback failure");
        try (var pool = new ParallelWorldTicker<Object>(2, Thread::new)) {
            AsyncWorldTicker.tickFull(pool, List.of(first, second), world -> {
                if (world == second) {
                    ready.countDown();
                    while (answered.getCount() != 0) {
                        AsyncWorldTicker.checkpoint();
                        Thread.onSpinWait();
                    }
                    return;
                }
                try {
                    assertTrue(ready.await(4, TimeUnit.SECONDS));
                    assertSame(original, assertThrows(IllegalArgumentException.class, () -> AsyncWorldTicker.run(() -> { throw original; })));
                    AsyncWorldTicker.run(() -> {
                        assertThrows(IllegalStateException.class, pool::close);
                        assertThrows(IllegalStateException.class, () -> AsyncWorldTicker.tickFull(pool, List.of(second), w -> fail()));
                    });
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                } finally {
                    answered.countDown();
                }
            });
        }
    }

    @Test
    void drainFailedOwnersAndRejectedSubmissionsWithoutLosingInterrupt() {
        var original = new IllegalStateException("failed owner");
        var count = new AtomicInteger();
        try (var pool = new ParallelWorldTicker<Integer>(2, Thread::new)) {
            Thread.currentThread().interrupt();
            try {
                assertSame(original, assertThrows(IllegalStateException.class, () -> AsyncWorldTicker.tickFull(pool, List.of(1, 2, 3), world -> {
                    if (world == 1) throw original;
                    AsyncWorldTicker.run(count::incrementAndGet);
                })));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertEquals(1, count.get());
            assertFalse(AsyncWorldTicker.isCoordinating());
        }
        var created = new AtomicInteger();
        try (var pool = new ParallelWorldTicker<Integer>(2, task -> {
            if (created.incrementAndGet() == 2) throw original;
            return new Thread(task);
        })) {
            assertSame(original, assertThrows(IllegalStateException.class, () -> AsyncWorldTicker.tickFull(pool, List.of(1, 2), w -> AsyncWorldTicker.run(count::incrementAndGet))));
            assertEquals(2, count.get());
        }
    }
}
