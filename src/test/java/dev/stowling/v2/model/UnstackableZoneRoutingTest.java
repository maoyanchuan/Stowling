package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.config.V2ValidationException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UnstackableZoneRoutingTest {
    @TempDir
    Path directory;

    @Test
    void persistsDedicatedZoneAndMigratesAllRetiredSwitchValuesToBaseline() throws Exception {
        var overflow = new RegionDefinition(UUID.randomUUID(), "Overflow", 20, 64, 0,
                21, 64, 0);
        var source = new RegionDefinition(UUID.randomUUID(), "Source", 30, 64, 0,
                31, 64, 0);
        var options = new Gson().fromJson("{\"scopeMode\":\"selection\","
                + "\"recognitionMode\":\"unstackable\",\"unstackableOverflowRef\":\"region:"
                + overflow.id() + "\"}", CategoryZoneOptions.class);
        var binding = new CategoryBindingDefinition(UUID.randomUUID(),
                new AreaBounds(0, 64, 0, 0, 64, 0),
                new AreaBounds(0, 60, 0, 0, 60, 0), "UNSTACKABLE_ITEMS");
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Armor", List.of(binding),
                null, options);
        var baseline = definition(source, zone);
        var tasks = AutoClassifyTaskFactory.tasks(baseline, List.of());
        assertTrue(AutoClassifyDefinition.isClassificationRound(tasks.getFirst().steps()));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), tasks,
                List.of(source, overflow), List.of(zone), List.of(), List.of(), List.of(baseline));
        ConfigValidator.requireValid(config);
        for (Boolean routing : java.util.Arrays.asList(null, false, true)) {
            for (Boolean pause : java.util.Arrays.asList(null, false, true)) {
                var json = new Gson().toJsonTree(config).getAsJsonObject();
                var owner = json.getAsJsonArray("autoClassifyTasks").get(0).getAsJsonObject();
                if (routing != null) owner.addProperty("unstackableZoneRoutingEnabled", routing);
                if (pause != null) owner.addProperty("foodPauseResumeEnabled", pause);
                Path file = directory.resolve("config-" + routing + "-" + pause + ".json");
                Files.writeString(file, json.toString());
                var store = new ConfigStore(file);
                var snapshot = store.read();
                store.save(snapshot.revision(), snapshot.config());
                var restored = new ConfigStore(file).read().config();
                assertEquals(options, restored.categoryZones().getFirst().categoryOptions());
                assertTrue(AutoClassifyDefinition.isClassificationRound(restored.tasks().getFirst().steps()));
                assertFalse(Files.readString(file).contains("unstackableZoneRoutingEnabled"));
                assertFalse(Files.readString(file).contains("foodPauseResumeEnabled"));
            }
        }
        assertThrows(V2ValidationException.class, () -> ConfigValidator.requireValid(
                new AppConfig(config.schemaVersion(), List.of(), tasks,
                        List.of(source), List.of(zone), List.of(), List.of(), List.of(baseline))));
    }

    private static AutoClassifyDefinition definition(RegionDefinition source,
            CategoryZoneDefinition zone) {
        return new AutoClassifyDefinition(UUID.randomUUID(), "Sort", false, false, true,
                null, null, "region:" + source.id(),
                List.of(new AutoClassifyAreaDefinition("category-zone:" + zone.id())),
                TaskPriority.NORMAL, false, null, null, null, null,
                AutoClassifyDefinition.Kind.CLASSIFICATION, null, null, null, null,
                null, null);
    }
}
