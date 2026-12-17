package dev.stowling.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.client.menu.TaskEditorData.RestockSource;
import dev.stowling.client.menu.TaskEditorData.TaskType;
import dev.stowling.domain.BlockPosition;
import dev.stowling.schedule.StopOutcome;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.control.AutoEatTask;
import dev.stowling.v2.control.CoordinateRequest;
import dev.stowling.v2.control.TaskFolderRequest;
import dev.stowling.v2.control.TaskRequest;
import dev.stowling.v2.control.TaskStepRequest;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.runtime.TaskRunManager;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Phase3MenuDataTest {
    @TempDir Path directory;

    private V2ControlServiceImpl controls() {
        var store = new ConfigStore(directory.resolve("phase3.json"));
        store.loadOrReset();
        var runs = new TaskRunManager(new NavigationPort() {
            public NavigationStatus start(BlockPosition target) {
                return NavigationStatus.NAVIGATING;
            }

            public NavigationStatus status(BlockPosition target) {
                return NavigationStatus.NAVIGATING;
            }

            public void cancel() {
                // No game client in this test.
            }

            public StopOutcome requestStop() {
                return StopOutcome.CLEAN;
            }
        });
        return new V2ControlServiceImpl(store, runs, List::of);
    }

    @Test
    void listsCopiesAndDeletesTasksAcrossFoldersAndTypes() {
        var controls = controls();
        var folder = controls.createTaskFolder(new TaskFolderRequest("日常")).folders().getFirst();
        var point = controls.createCoordinate(
                new CoordinateRequest("基地", 1, 64, 2, "minecraft:overworld", null))
                .coordinates().getFirst();

        controls.createTask(new TaskRequest("去基地", TaskPriority.NORMAL, false,
                List.of(new TaskStepRequest(null, "MOVE_TO_COORDINATE",
                        Map.of("targetRef", "coordinate:" + point.id()))),
                null, null, false, false, folder.id(), null, null));
        controls.saveAutoEatTask(null, controls.autoEatTasks().revision(),
                new AutoEatTask.Settings("吃面包", "minecraft:bread", null, 14, 5, false));

        var all = TaskEditorData.listAll(controls);
        assertEquals(2, all.size());
        var move = all.stream().filter(e -> e.type() == TaskType.MOVE).findFirst().orElseThrow();
        assertEquals("日常", move.folderName());
        assertTrue(move.matches("基地"));

        TaskEditorData.copyTask(controls, move);
        var afterCopy = TaskEditorData.listAll(controls);
        assertEquals(3, afterCopy.size());
        var copied = afterCopy.stream()
                .filter(e -> "去基地 副本".equals(e.name())).findFirst().orElseThrow();
        TaskEditorData.deleteTask(controls, copied);
        assertEquals(2, TaskEditorData.listAll(controls).size());
    }

    @Test
    void roundTripsRestockSourcesAndStringLists() {
        var sources = List.of(
                new RestockSource("CHEST", "coordinate:1"),
                new RestockSource("WAREHOUSE", "warehouse:2"));
        var json = TaskEditorData.toJsonRestockSources(sources);
        assertEquals(sources, TaskEditorData.parseRestockSources(json));
        assertEquals("CATEGORY_ZONE", TaskEditorData.restockKindForRef("category-zone:abc"));
        assertFalse(TaskEditorData.parseStringList("[\"a\",\"b\",\"a\"]").isEmpty());
        assertEquals(2, TaskEditorData.parseStringList("[\"a\",\"b\",\"a\"]").size());
    }
}
