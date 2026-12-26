package dev.stowling.v2.config;

import dev.stowling.v2.control.AutoEatTask;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.AutoEatOptions;
import dev.stowling.v2.model.TaskPriority;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AutoEatOptionsPersistenceTest {
    @Test
    void stopWhenFullDefaultsToTrueForOlderConstructors() {
        var options = new AutoEatOptions(false, null, 64);
        assertTrue(options.stopWhenFull());
    }

    @Test
    void stopWhenFullRoundTripsThroughConfigStoreAndDefaultsWhenMissing(@TempDir Path tempDir)
            throws Exception {
        var file = tempDir.resolve("config.json");
        var store = new ConfigStore(file);
        store.loadOrReset();
        var service = new V2ControlServiceImpl(store, List::of);
        var initial = service.autoEatTasks();
        var saved = service.saveAutoEatTask(null, initial.revision(), new AutoEatTask.Settings(
                "吃一口测试", "minecraft:bread", null, 14, 5, false,
                TaskPriority.URGENT, false, 64, null, true, null, false));
        assertFalse(saved.items().getFirst().settings().stopWhenFull());
        var started = service.setAutoEatListening(saved.taskId(),
                new dev.stowling.v2.control.RevisionRequest(saved.revision()), true);
        assertTrue(started.items().getFirst().settings().enabled());
        service.disableAutoEatListeningOnFailure(saved.taskId());
        assertFalse(service.autoEatTasks().items().getFirst().settings().enabled());

        var reloaded = new V2ControlServiceImpl(new ConfigStore(file), List::of).autoEatTasks();
        assertFalse(reloaded.items().getFirst().settings().stopWhenFull());

        String stripped = Files.readString(file)
                .replaceAll(",\\s*\"stopWhenFull\"\\s*:\\s*false", "");
        Files.writeString(file, stripped);
        var migrated = new V2ControlServiceImpl(new ConfigStore(file), List::of).autoEatTasks();
        assertTrue(migrated.items().getFirst().settings().stopWhenFull());
    }
}
