package org.snowballmc.snowball.experimental.world;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(15)
class ParallelWorldTickerTestSuite {
    @Test
    void activeRoundsParkAllOwnersPreserveOrderAndDrainBeforeTheNextBatch() {
        var worlds = java.util.stream.IntStream.range(0, 35).boxed().toList();
        var commits = new ArrayList<Integer>();
        var coordinator = Thread.currentThread();
        var finished = new AtomicInteger();
        try (var pool = new ParallelWorldTicker<Integer>(3, Thread::new)) {
            var duplicate = new ArrayList<>(worlds);
            duplicate.add(worlds.getFirst());
            assertThrows(IllegalArgumentException.class, () -> AsyncWorldTicker.tick(pool, duplicate, commits::add));
            assertTrue(commits.isEmpty());
            AsyncWorldTicker.tick(pool, worlds, id -> {
                assertTrue(AsyncWorldTicker.active(id));
                assertEquals(id / 3 * 3, finished.get());
                assertThrows(IllegalStateException.class, () -> AsyncWorldTicker.onCoordinator(-1, () -> {}));
                AsyncWorldTicker.onCoordinator(id, () -> {
                    assertSame(coordinator, Thread.currentThread());
                    assertFalse(AsyncWorldTicker.active(id));
                    commits.add(id);
                });
                assertEquals(Math.min(35, id / 3 * 3 + 3), commits.size());
                finished.incrementAndGet();
            });
            assertEquals(worlds, commits);
            assertEquals(35, finished.get());
            pool.tick(worlds.subList(0, 3), world -> assertFalse(AsyncWorldTicker.active(world)));
        }
    }

    @Test
    void activeFailureReleasesPeersWithoutReplayOrFurtherCallbacks() {
        for (int phase = 0; phase < 3; ++phase) {
            final int step = phase;
            var failure = new IllegalStateException("stage " + step);
            var exits = new AtomicInteger();
            var commits = new ArrayList<Integer>();
            try (var pool = new ParallelWorldTicker<Integer>(2, Thread::new)) {
                var actual = assertThrows(IllegalStateException.class, () -> AsyncWorldTicker.tick(pool, List.of(1, 2, 3), id -> {
                    try {
                        if (id == 1 && step == 0) throw failure;
                        AsyncWorldTicker.onCoordinator(id, () -> {
                            commits.add(id);
                            if (id == 1 && step == 1) throw failure;
                        });
                        if (id == 1 && step == 2) throw failure;
                    } finally {
                        exits.incrementAndGet();
                    }
                }));
                assertSame(failure, actual);
                assertEquals(2, exits.get());
                assertEquals(List.of(1, 2).subList(0, step), commits);
                assertThrows(IllegalStateException.class, () -> AsyncWorldTicker.tick(pool, List.of(4), commits::add));
            }
        }
    }

    @Test
    void activeSubmissionFailureReleasesAlreadyParkedOwner() {
        var exits = new AtomicInteger();
        var count = new AtomicInteger();
        try (var pool = new ParallelWorldTicker<Integer>(2, task -> {
            if (count.incrementAndGet() == 2) throw new RejectedExecutionException();
            return new Thread(task);
        })) {
            assertThrows(RejectedExecutionException.class, () -> AsyncWorldTicker.tick(pool, List.of(1, 2), id -> {
                try {
                    AsyncWorldTicker.onCoordinator(id, () -> { throw new AssertionError(); });
                } finally {
                    exits.incrementAndGet();
                }
            }));
            assertEquals(1, exits.get());
        }
    }

    @Test
    void runsWorldsConcurrentlyWithExclusiveIdentityAndReusesFixedWorkers() {
        record World(String name) {}
        World first = new World("same");
        World second = new World("same");
        World third = new World("same");
        Thread coordinator = Thread.currentThread();
        var entered = new CountDownLatch(2);
        var workerThreads = Collections.synchronizedSet(new HashSet<Thread>());
        var created = new ArrayList<Thread>();

        try (var pool = new ParallelWorldTicker<World>(2, recordingFactory(created))) {
            pool.tick(List.of(first, second), world -> {
                assertNotSame(coordinator, Thread.currentThread());
                workerThreads.add(Thread.currentThread());
                assertTrue(ParallelWorldTicker.owns(world));
                assertFalse(ParallelWorldTicker.owns(world == first ? second : first));
                assertFalse(ParallelWorldTicker.owns(third));
                assertFalse(ParallelWorldTicker.owns(null));
                assertThrows(IllegalStateException.class, pool::close);
                entered.countDown();
                await(entered);
            });
            assertEquals(2, workerThreads.size());
            assertFalse(ParallelWorldTicker.owns(first));
            int[] completed = new int[1];
            pool.tick(List.of(third), world -> {
                assertTrue(workerThreads.contains(Thread.currentThread()));
                assertTrue(ParallelWorldTicker.owns(third));
                assertFalse(ParallelWorldTicker.owns(first));
                assertFalse(ParallelWorldTicker.owns(second));
                completed[0]++;
            });
            assertEquals(1, completed[0]);
        }
        assertEquals(2, created.size());
        assertTrue(created.stream().noneMatch(Thread::isAlive));
    }

    @Test
    void waitsForPeersAfterAnErrorAndDoesNotRetryTheRound() {
        var entered = new CountDownLatch(2);
        var firstFailed = new CountDownLatch(1);
        var siblingFinished = new AtomicBoolean();
        var firstError = new AssertionError("first world");
        var secondError = new IllegalStateException("second world");
        try (var pool = new ParallelWorldTicker<Integer>(2, Thread::new)) {
            var actual = assertThrows(AssertionError.class, () -> pool.tick(List.of(1, 2), world -> {
                entered.countDown();
                await(entered);
                if (world == 1) {
                    firstFailed.countDown();
                    throw firstError;
                }
                await(firstFailed);
                siblingFinished.set(true);
                throw secondError;
            }));
            assertSame(firstError, actual);
            assertEquals(List.of(secondError), List.of(actual.getSuppressed()));
            assertTrue(siblingFinished.get());
            assertThrows(IllegalStateException.class, () -> pool.tick(List.of(1), world -> {}));
        }
    }

    @Test
    void drainsAcceptedTasksWhenLaterWorkerCreationFails() {
        var creatingSecond = new CountDownLatch(1);
        var finished = new AtomicBoolean();
        var factoryCalls = new AtomicInteger();
        var rejection = new RejectedExecutionException("injected failure creating worker");
        try (var pool = new ParallelWorldTicker<Integer>(2, runnable -> {
            if (factoryCalls.incrementAndGet() == 2) {
                creatingSecond.countDown();
                throw rejection;
            }
            return new Thread(runnable);
        })) {
            assertSame(rejection, assertThrows(RejectedExecutionException.class, () -> pool.tick(List.of(1, 2), world -> {
                assertEquals(1, world);
                await(creatingSecond);
                finished.set(true);
            })));
            assertTrue(finished.get());
        }
    }

    @Test
    void interruptionsDoNotCancelWorkersAndAreRestoredAfterTickAndClose() {
        Thread coordinator = Thread.currentThread();
        var finished = new AtomicBoolean();
        var created = new ArrayList<Thread>();
        var pool = new ParallelWorldTicker<Integer>(1, recordingFactory(created));
        try {
            pool.tick(List.of(1), world -> {
                coordinator.interrupt();
                finished.set(true);
            });
            assertTrue(coordinator.isInterrupted());
            assertTrue(finished.get());
            pool.close();
            assertTrue(coordinator.isInterrupted());
            assertTrue(created.stream().noneMatch(Thread::isAlive));
            assertThrows(IllegalStateException.class, () -> pool.tick(List.of(1), world -> {}));
        } finally {
            Thread.interrupted();
            pool.close();
        }
    }

    @Test
    void rejectsDuplicatesAndOversizedBatchesBeforeAnyWorkerStarts() {
        var created = new ArrayList<Thread>();
        var world = new Object();
        try (var pool = new ParallelWorldTicker<Object>(2, recordingFactory(created))) {
            assertThrows(IllegalArgumentException.class, () -> pool.tick(List.of(world, world), ignored -> {}));
            assertThrows(IllegalArgumentException.class,
                () -> pool.tick(Collections.nCopies(ParallelWorldTicker.MAX_WORLDS + 1, world), ignored -> {}));
        }
        assertTrue(created.isEmpty());
    }

    @Test
    void batchesAreBoundedAndRejectRepeatedWorldAcrossBoundariesBeforeDispatch() {
        var worlds = new ArrayList<Object>();
        for (int i = 0; i < 35; i++) worlds.add(new Object());
        var visits = java.util.concurrent.ConcurrentHashMap.newKeySet();
        try (var pool = new ParallelWorldTicker<Object>(3, Thread::new)) {
            worlds.add(worlds.getFirst());
            assertThrows(IllegalArgumentException.class, () -> pool.tickBatches(worlds, visits::add));
            assertTrue(visits.isEmpty());
            worlds.removeLast();
            pool.tickBatches(worlds, world -> {
                assertTrue(ParallelWorldTicker.owns(world));
                assertTrue(visits.add(world));
                if (world == worlds.get(16)) assertTrue(visits.containsAll(worlds.subList(0, 16)));
            });
            assertEquals(worlds.size(), visits.size());
        }
    }

    @Test
    void failedBatchNeverAdmitsLaterWorlds() {
        var worlds = java.util.stream.IntStream.range(0, 33).boxed().toList();
        var later = new AtomicInteger();
        try (var pool = new ParallelWorldTicker<Integer>(2, Thread::new)) {
            assertThrows(IllegalStateException.class, () -> pool.tickBatches(worlds, world -> {
                if (world >= 16) later.incrementAndGet();
                if (world == 2) throw new IllegalStateException("abort");
            }));
            assertEquals(0, later.get());
        }
    }

    private static ThreadFactory recordingFactory(List<Thread> created) {
        return work -> {
            Thread thread = new Thread(work);
            created.add(thread);
            return thread;
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "peer failed to reach barrier");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }
}
