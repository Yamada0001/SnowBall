package org.snowballmc.snowball.experimental.sensors;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.snowballmc.snowball.experimental.ExperimentalConfig;

/** Owner-side bridge for audited vanilla sensor distance sorts. */
public final class SensorDistanceSort {
    private SensorDistanceSort() {
    }

    public static boolean trySort(final ServerLevel level, final LivingEntity body, final List<? extends Entity> candidates) {
        if (!ParallelSensorPhase.supportsSize(candidates.size())) {
            return false;
        }
        final var settings = ExperimentalConfig.current().sensors();
        if (!settings.enabled()) {
            return false;
        }
        final var server = level.getServer();
        // A PWT worker owns only its currently bound world, never the entire server.
        final boolean owner = Thread.currentThread() == server.getRunningThread()
            || TickThread.isWorldTickThread() && TickThread.isTickThreadFor(level);
        if (!owner || body.level() != level || body.isRemoved()
            || level.tickRateManager().isEntityFrozen(body)) {
            return false;
        }
        return server.snowballSensorPhase.trySort(candidates, body::distanceToSqr, settings.maxThreads());
    }
}
