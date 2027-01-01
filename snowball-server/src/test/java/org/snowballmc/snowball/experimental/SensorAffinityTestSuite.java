package org.snowballmc.snowball.experimental;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.util.BitSet;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SensorAffinityTestSuite {
    @Test
    @EnabledOnOs({OS.LINUX, OS.WINDOWS})
    void onlyRestrictsTheDedicatedWorkerAndNeverAppliesAPartialMask() throws Exception {
        BitSet creator;
        try {
            creator = SensorAffinity.currentMask();
        } catch (UnsupportedOperationException unsupported) {
            assumeTrue(false, unsupported.getMessage());
            return;
        }
        var task = new FutureTask<Void>(() -> {
            BitSet initial = SensorAffinity.currentMask();
            int core = initial.nextSetBit(0);
            assertTrue(core >= 0);
            SensorAffinity.bindCurrentThread(List.of());
            SensorAffinity.bindCurrentThread(List.of(core, SensorAffinity.CPU_LIMIT));
            assertEquals(initial, SensorAffinity.currentMask());
            SensorAffinity.bindCurrentThread(List.of(core));
            BitSet restricted = SensorAffinity.currentMask();
            assertEquals(1, restricted.cardinality());
            assertTrue(restricted.get(core));
            return null;
        });
        // The worker exits here; never modify the test executor or a shared pool thread.
        Thread.ofPlatform().start(task);
        task.get(10, TimeUnit.SECONDS);
        assertEquals(creator, SensorAffinity.currentMask());
    }

    @Test
    void virtualThreadFallsBackWithoutTouchingItsCarrier() throws Exception {
        var task = new FutureTask<Void>(() -> {
            assertThrows(UnsupportedOperationException.class, SensorAffinity::currentMask);
            SensorAffinity.bindCurrentThread(List.of(0));
            return null;
        });
        Thread.ofVirtual().start(task);
        task.get(10, TimeUnit.SECONDS);
    }
}
