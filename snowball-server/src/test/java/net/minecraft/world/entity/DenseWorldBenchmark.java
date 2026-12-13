package net.minecraft.world.entity;

import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.entrypoint.dependency.SimpleMetaDependencyTree;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.IntConsumer;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LinearPalette;

public final class DenseWorldBenchmark {
    private static volatile Object sink;
    private static volatile int count;

    public static void main(String[] args) {
        PluginMeta[] plugins = new PluginMeta[128];
        for (int i = 0; i < plugins.length; i++) {
            String name = "P" + i;
            List<String> dependencies = i == 0 ? List.of() : List.of("P" + (i - 1));
            plugins[i] = (PluginMeta) Proxy.newProxyInstance(PluginMeta.class.getClassLoader(), new Class<?>[]{PluginMeta.class},
                (proxy, method, params) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "getPluginDependencies" -> dependencies;
                    case "getPluginSoftDependencies", "getProvidedPlugins" -> List.of();
                    default -> throw new AssertionError(method);
                });
        }
        measure("graph-build-and-128-queries", 16, i -> {
            var tree = build(plugins);
            int hits = 0;
            for (PluginMeta target : plugins) if (tree.isTransitiveDependency(plugins[127], target)) hits++;
            if (hits != 128) throw new AssertionError(hits);
            count = hits;
        });
        var tree = build(plugins);
        measure("graph-repeat", 4096, i -> count = tree.isTransitiveDependency(plugins[127], plugins[i & 127]) ? 1 : 0);
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        for (int bits : new int[]{4, 8}) {
            var palette = LinearPalette.create(bits, List.of(Blocks.STONE.defaultBlockState(), Blocks.DIRT.defaultBlockState(),
                Blocks.AIR.defaultBlockState(), Blocks.WHEAT.defaultBlockState()));
            var layers = new SimpleBitStorage(bits, 4096);
            var mixed = new SimpleBitStorage(bits, 4096);
            var random = new Random(171);
            for (int i = 0; i < 4096; i++) {
                layers.set(i, (i / 256) % 3);
                mixed.set(i, random.nextInt(4));
            }
            measure("layers-" + bits, 1500, i -> sink = layers.moonrise$countBlocks(palette));
            measure("mixed-" + bits, 750, i -> sink = mixed.moonrise$countBlocks(palette));
        }
    }

    private static SimpleMetaDependencyTree build(PluginMeta[] plugins) {
        var tree = new SimpleMetaDependencyTree();
        for (var plugin : plugins) tree.add(plugin);
        return tree;
    }

    private static void measure(String name, int n, IntConsumer action) {
        long[] samples = new long[7];
        for (int round = -4; round < samples.length; round++) {
            long start = System.nanoTime();
            for (int i = 0; i < n; i++) action.accept(i);
            long elapsed = System.nanoTime() - start;
            if (round >= 0) samples[round] = elapsed;
        }
        Arrays.sort(samples);
        System.out.printf(Locale.ROOT, "DENSE %s %.2f ns/op%n", name, samples[3] / (double)n);
    }
}
