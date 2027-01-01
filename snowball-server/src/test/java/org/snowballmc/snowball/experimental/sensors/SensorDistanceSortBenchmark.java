package org.snowballmc.snowball.experimental.sensors;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/** Run main on the server test runtime classpath; the numbers describe sorting, not whole-server TPS. */
public final class SensorDistanceSortBenchmark {
    private static final int WARMUP = 5;
    private static final int ROUNDS = 9;
    private static final Point OWNER = new Point(-1, 0.25, 8, -0.75);
    private static volatile List<Point> sink;

    public static void main(final String[] args) {
        System.out.printf(Locale.ROOT, "%s %s; %s; %d CPUs; 1 sensor worker; %d warmups, %d measured rounds%n",
            System.getProperty("java.vm.name"), Runtime.version(), System.getProperty("os.name"),
            Runtime.getRuntime().availableProcessors(), WARMUP, ROUNDS);
        try (var phase = new ParallelSensorPhase()) {
            for (final int size : new int[] {32, 128, 256, 1024, 2048, 4096}) {
                measure(phase, size, "random");
            }
            measure(phase, 4096, "ties");
            measure(phase, 4096, "ordered");
        }
    }

    private static void measure(final ParallelSensorPhase phase, final int size, final String shape) {
        final var random = new Random(42);
        final List<List<Point>> samples = new ArrayList<>();
        for (int sample = 0; sample < 32; sample++) {
            final List<Point> points = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                points.add(shape.equals("ties") ? new Point(i, random.nextInt(8), 0, 0)
                    : new Point(i, random.nextDouble(-32, 32), random.nextDouble(-16, 16), random.nextDouble(-32, 32)));
            }
            final List<Point> expected = new ArrayList<>(points);
            expected.sort(Comparator.comparingDouble(OWNER::distanceToSqr));
            final List<Point> input = shape.equals("ordered") ? expected : points;
            final List<Point> actual = new ArrayList<>(input);
            if (!phase.trySort(actual, OWNER::distanceToSqr, 1)) {
                if (!actual.equals(input)) throw new AssertionError("Partial publication");
                actual.sort(Comparator.comparingDouble(OWNER::distanceToSqr));
            }
            if (!actual.equals(expected)) throw new AssertionError("Unexpected order: " + shape + "/" + size);
            samples.add(input);
        }

        final int iterations = Math.max(100, 350_000 / size);
        final long[][] times = new long[2][ROUNDS];
        int fallbacks = 0;
        for (int round = -WARMUP; round < ROUNDS; round++) {
            for (int pass = 0; pass < 2; pass++) {
                final int variant = (round + pass) & 1; // Alternate which implementation runs first.
                final long start = System.nanoTime();
                for (int i = 0; i < iterations; i++) {
                    final List<Point> input = new ArrayList<>(samples.get(i % samples.size()));
                    if (variant == 0 || !phase.trySort(input, OWNER::distanceToSqr, 1)) {
                        if (variant == 1 && round >= 0) fallbacks++;
                        input.sort(Comparator.comparingDouble(OWNER::distanceToSqr));
                    }
                    sink = input;
                }
                if (round >= 0) times[variant][round] = System.nanoTime() - start;
            }
        }
        Arrays.sort(times[0]);
        Arrays.sort(times[1]);
        final double vanilla = (double) times[0][ROUNDS / 2] / iterations;
        final double optimized = (double) times[1][ROUNDS / 2] / iterations;
        System.out.printf(Locale.ROOT, "%s/%d vanilla=%.1f ns/op optimized=%.1f ns/op %.2fx fallbacks=%d/%d%n",
            shape, size, vanilla, optimized, vanilla / optimized, fallbacks, iterations * ROUNDS);
    }

    private record Point(int id, double x, double y, double z) {
        double distanceToSqr(final Point other) {
            final double dx = this.x - other.x;
            final double dy = this.y - other.y;
            final double dz = this.z - other.z;
            return dx * dx + dy * dy + dz * dz;
        }
    }
}
