package org.snowballmc.snowball.experimental;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ExperimentalConfigTestSuite {
    @TempDir Path directory;

    @Test
    void bundledTemplateOwnsExactlyTheVerifiedSettingsAndDoesNotOverwrite() throws Exception {
        Path path = directory.resolve(ExperimentalConfig.FILE);
        ExperimentalConfig.createIfMissing(path);
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.loadFromString(Files.readString(path));
        assertEquals(24, ExperimentalConfig.keys().size());
        assertEquals(ExperimentalConfig.keys(), yaml.getKeys(true).stream()
            .filter(key -> !yaml.isConfigurationSection(key)).collect(Collectors.toSet()));
        var warnings = new ArrayList<String>();
        assertEquals(ExperimentalConfig.parse(new YamlConfiguration(), 16, false, warnings::add),
            ExperimentalConfig.parse(yaml, 16, false, warnings::add));
        assertTrue(warnings.isEmpty());
        String custom = Files.readString(path).replace("thread-count: 4", "thread-count: 6");
        Files.writeString(path, custom);
        ExperimentalConfig.createIfMissing(path);
        assertEquals(custom, Files.readString(path));
    }

    @Test
    void calculatesThreadsAndClampsExactlyTheDocumentedOptions() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("async.parallel-sensors.enable", true);
        yaml.set("async.parallel-sensors.max-threads", -2);
        yaml.set("network.raytrace-entity-culling.enabled", true);
        yaml.set("network.raytrace-entity-culling.check-interval-ms", 1);
        yaml.set("network.raytrace-entity-culling.max-trace-distance", 256);
        yaml.set("network.raytrace-entity-culling.skipped-entity-types", List.of("Item_Frame", "minecraft:villager"));
        var config = ExperimentalConfig.parse(yaml, 32, false, reason -> fail(reason));
        assertTrue(config.sensors().enabled());
        assertEquals(30, config.sensors().maxThreads());
        assertTrue(config.culling().enabled());
        assertEquals(4, config.culling().threads());
        assertEquals(10, config.culling().checkIntervalMs());
        assertEquals(160, config.culling().maxTraceDistance());
        assertEquals(List.of("minecraft:item_frame", "minecraft:villager"), config.culling().skippedEntityTypes());
    }

    @Test
    void manualWorldTickingRequiresOptInAndAtLeastTwoWorkers() {
        YamlConfiguration yaml = new YamlConfiguration();
        assertFalse(ExperimentalConfig.parse(yaml, 16, false, warning -> fail(warning)).world().enabled());
        assertFalse(ExperimentalConfig.parse(yaml, 16, false, warning -> fail(warning)).world().activeWorlds());
        assertFalse(ExperimentalConfig.parse(yaml, 16, false, warning -> fail(warning)).world().disableWorldTimePacketReuse());
        yaml.set("async.parallel-world-ticking.disable-world-time-packet-reuse", true);
        yaml.set("async.parallel-world-ticking.active-worlds", true);
        assertFalse(ExperimentalConfig.parse(yaml, 16, false, warning -> fail(warning)).world().activeWorlds());
        yaml.set("async.parallel-world-ticking.enable", true);
        for (int count : List.of(1, 2, 16, 17, 257, Integer.MAX_VALUE)) {
            yaml.set("async.parallel-world-ticking.thread-count", count);
            var world = ExperimentalConfig.parse(yaml, 4, false, ignored -> {}).world();
            assertTrue(world.requested());
            assertEquals(count > 1, world.enabled());
            assertEquals(world.enabled(), world.activeWorlds());
            assertTrue(world.disableWorldTimePacketReuse());
            assertEquals(Math.min(count, 16), world.threadCount());
        }
        yaml.set("async.parallel-world-ticking.thread-count", 0);
        assertFalse(ExperimentalConfig.parse(yaml, 16, false, ignored -> {}).world().enabled());
    }

    @Test
    void automaticAllocationUsesOnlyTheWorldCpuBudget() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("async.auto-thread-allocation", true);
        yaml.set("async.parallel-world-ticking.thread-count", 1);
        var warnings = new ArrayList<String>();
        var small = ExperimentalConfig.parse(yaml, 5, false, warnings::add);
        assertFalse(small.autoThreadAllocation());
        assertFalse(small.world().enabled());
        assertTrue(warnings.stream().anyMatch(warning -> warning.contains("auto-thread-allocation")));
        for (int[] budget : new int[][]{{6, 2}, {8, 2}, {9, 3}, {11, 3}, {12, 4}, {15, 4}, {16, 5}, {128, 5}}) {
            var settings = ExperimentalConfig.parse(yaml, budget[0], false, warning -> fail(warning));
            assertTrue(settings.autoThreadAllocation());
            assertTrue(settings.world().requested());
            assertTrue(settings.world().enabled());
            assertEquals(budget[1], settings.world().threadCount());
            assertFalse(settings.sensors().enabled());
        }
        yaml.set("async.parallel-world-ticking.enable", true);
        yaml.set("async.parallel-world-ticking.thread-count", 3);
        var manual = ExperimentalConfig.parse(yaml, 5, false, ignored -> {}).world();
        assertTrue(manual.enabled());
        assertEquals(3, manual.threadCount());
        yaml.set("async.parallel-world-ticking.disable-hard-throw", true);
        assertFalse(ExperimentalConfig.parse(yaml, 16, false, warnings::add).world().enabled());
        assertTrue(warnings.stream().anyMatch(warning -> warning.contains("disable-hard-throw")));
    }

    @Test
    void refusesUnsafeValuesWithoutDisablingOtherModules() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("async.parallel-world-ticking.enable", true);
        yaml.set("async.parallel-world-ticking.disable-hard-throw", true);
        yaml.set("async.parallel-sensors.enable", true);
        yaml.set("network.raytrace-entity-culling.enabled", true);
        yaml.set("network.raytrace-entity-culling.aabb-expansion", Double.NaN);
        var warnings = new ArrayList<String>();
        var config = ExperimentalConfig.parse(yaml, 4, false, warnings::add);
        assertFalse(config.world().enabled());
        assertFalse(config.world().activeWorlds());
        assertTrue(config.sensors().enabled());
        assertFalse(config.culling().enabled());
        assertTrue(warnings.stream().anyMatch(line -> line.contains("disable-hard-throw")));
        assertTrue(warnings.stream().anyMatch(line -> line.contains("aabb-expansion")));
    }

    @Test
    void affinityRequiresBothGatesAndPublishesAnImmutableSortedMask() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("async.parallel-sensors.enable", true);
        yaml.set("async.guru-mode.parallel-sensors-affinity", List.of(7, 1, 7));
        for (boolean gate : List.of(false, true)) {
            yaml.set("async.guru-mode-enable", gate);
            for (boolean property : List.of(false, true)) {
                var warnings = new ArrayList<String>();
                var config = ExperimentalConfig.parse(yaml, 4, property, warnings::add);
                assertTrue(config.sensors().enabled());
                assertEquals(gate && property, config.guruMode());
                // CPU IDs need not be contiguous with the JVM processor count in a cpuset.
                assertEquals(gate && property ? List.of(1, 7) : List.of(), config.sensors().affinity());
                assertEquals(gate && property, warnings.isEmpty());
                assertThrows(UnsupportedOperationException.class, () -> config.sensors().affinity().add(2));
            }
        }
        yaml.set("async.guru-mode.parallel-sensors-affinity", List.of(1, -1));
        var warnings = new ArrayList<String>();
        var invalid = ExperimentalConfig.parse(yaml, 4, true, warnings::add);
        assertTrue(invalid.sensors().enabled());
        assertTrue(invalid.sensors().affinity().isEmpty());
        assertTrue(warnings.getFirst().contains("parallel-sensors-affinity"));
    }

    @Test
    void commandsCanStageGatedOptionsAndReportResolvedBudgets() throws Exception {
        Path file = directory.resolve(ExperimentalConfig.FILE);
        String affinity = "async.guru-mode.parallel-sensors-affinity";
        String threads = "async.parallel-world-ticking.thread-count";
        String auto = "async.auto-thread-allocation";
        String guru = "async.guru-mode-enable";
        try {
            ExperimentalConfig.load(file, false);
            String initial = Files.readString(file);
            for (String invalid : List.of("[1, -1]", "[1024]", "[1.5]", "[true]", "0")) {
                assertThrows(IllegalArgumentException.class, () -> ExperimentalConfig.saveSetting(file, affinity, invalid));
            }
            assertThrows(IllegalArgumentException.class, () -> ExperimentalConfig.saveSetting(file, threads, "0"));
            assertThrows(IllegalArgumentException.class, () -> ExperimentalConfig.saveSetting(file, "async.parallel-world-ticking.disable-hard-throw", "true"));
            assertEquals(initial, Files.readString(file));
            ExperimentalConfig.saveSetting(file, affinity, "[2, 1]");
            assertEquals("[] [saved: [2, 1]]", ExperimentalConfig.describe(affinity));
            ExperimentalConfig.saveSetting(file, guru, "true");
            boolean property = Boolean.getBoolean("divinemc.async.guru");
            assertEquals(property ? "false (true after restart)" : "false [saved: true]", ExperimentalConfig.describe(guru));
            assertEquals(property ? "[] ([1, 2] after restart) [saved: [2, 1]]" : "[] [saved: [2, 1]]", ExperimentalConfig.describe(affinity));
            ExperimentalConfig.saveSetting(file, threads, "300");
            assertEquals("4 (16 after restart) [saved: 300]", ExperimentalConfig.describe(threads));
            ExperimentalConfig.saveSetting(file, auto, "true");
            boolean enoughCpus = Runtime.getRuntime().availableProcessors() >= 6;
            assertEquals(enoughCpus ? "false (true after restart)" : "false [saved: true]", ExperimentalConfig.describe(auto));
            ExperimentalConfig.load(file, false);
            assertEquals(enoughCpus, ExperimentalConfig.current().world().enabled());
            assertEquals(enoughCpus ? "true" : "false [saved: true]", ExperimentalConfig.describe(auto));
            assertTrue(Files.readString(file).contains("thread-count: 300"));
        } finally {
            ExperimentalConfig.load(directory.resolve("defaults.yml"), false);
        }
    }

    @Test
    void suggestionsAndDescriptionsFollowTheEffectiveValues() throws Exception {
        assertEquals(List.of("true", "false"), ExperimentalConfig.valueSuggestions("async.parallel-sensors.enable"));
        assertTrue(ExperimentalConfig.valueSuggestions("async.parallel-sensors.max-threads").isEmpty());
        assertEquals(List.of("false"), ExperimentalConfig.valueSuggestions("async.parallel-world-ticking.disable-hard-throw"));
        String key = "network.raytrace-entity-culling.max-trace-distance";
        Path file = directory.resolve("effective.yml");
        try {
            ExperimentalConfig.createIfMissing(file);
            String template = Files.readString(file);
            Files.writeString(file, template.replace("max-trace-distance: 64", "max-trace-distance: 256"));
            ExperimentalConfig.load(file, false);
            assertEquals("160 [saved: 256]", ExperimentalConfig.describe(key));
            Files.writeString(file, template.replace("max-trace-distance: 64", "max-trace-distance: 192")
                .replace("    visibility-timeout-ms: 1000", ""));
            ExperimentalConfig.load(file, true);
            assertEquals("160 [saved: 192]", ExperimentalConfig.describe(key));
            assertEquals("1000", ExperimentalConfig.describe("network.raytrace-entity-culling.visibility-timeout-ms"));
            ExperimentalConfig.saveSetting(file, key, "96");
            assertEquals("160 (96 after restart)", ExperimentalConfig.describe(key));
        } finally {
            ExperimentalConfig.load(directory.resolve("defaults.yml"), false);
        }
    }

    @Test
    void unknownEntityTypesAreReportedAndIgnoredWithoutDisablingCulling() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("network.raytrace-entity-culling.enabled", true);
        yaml.set("network.raytrace-entity-culling.skipped-entity-types", List.of("Villagr", "Villager"));
        var warnings = new ArrayList<String>();
        var config = ExperimentalConfig.parse(yaml, 4, false, "minecraft:villager"::equals, warnings::add);
        assertTrue(config.culling().enabled());
        assertEquals(List.of("minecraft:villager"), config.culling().skippedEntityTypes());
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains("unknown entity type minecraft:villagr"));
    }

    @Test
    void commandWritePreservesCommentsAndReloadDoesNotApplyPendingValues() throws Exception {
        Path file = directory.resolve(ExperimentalConfig.FILE);
        try {
            ExperimentalConfig.load(file, false);
            String before = Files.readString(file);
            assertFalse(ExperimentalConfig.current().sensors().enabled());
            assertThrows(IllegalArgumentException.class, () -> ExperimentalConfig.saveSetting(file, "async.parallel-sensors.enable", "maybe"));
            assertEquals(before, Files.readString(file));
            ExperimentalConfig.saveSetting(file, "async.parallel-sensors.enable", "true");
            ExperimentalConfig.load(file, true);
            var template = new YamlConfiguration();
            template.loadFromString(before);
            var saved = new YamlConfiguration();
            saved.loadFromString(Files.readString(file));
            var comments = template.getComments("async.parallel-sensors.enable");
            assertFalse(comments.isEmpty());
            assertEquals(comments, saved.getComments("async.parallel-sensors.enable"));
            assertFalse(ExperimentalConfig.current().sensors().enabled());
            assertEquals("false (true after restart)", ExperimentalConfig.describe("async.parallel-sensors.enable"));
            ExperimentalConfig.load(file, false);
            assertTrue(ExperimentalConfig.current().sensors().enabled());
            Files.writeString(file, "async: [\n");
            ExperimentalConfig.load(file, true);
            assertTrue(ExperimentalConfig.current().sensors().enabled());
            assertEquals("async: [\n", Files.readString(file));
        } finally {
            ExperimentalConfig.load(directory.resolve("defaults.yml"), false);
        }
    }
}
