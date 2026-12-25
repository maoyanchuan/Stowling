package dev.stowling.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.JsonParser;
import dev.stowling.client.menu.TaskMenuData.Page;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.control.AutoEatTask;
import dev.stowling.v2.control.RegionRequest;
import dev.stowling.v2.control.TaskRequest;
import dev.stowling.v2.control.TaskStepRequest;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskSchedule;
import dev.stowling.v2.model.TaskStep;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskMenuTest {
    @TempDir Path directory;

    private V2ControlServiceImpl controls() {
        var point = new CoordinatePoint(UUID.randomUUID(), "Home", 0, 64, 0);
        var steps = List.of(TaskStep.action(UUID.randomUUID(), "MOVE_TO_COORDINATE",
                Map.of("targetRef", "coordinate:" + point.id())));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point),
                List.of(new TaskDefinition(UUID.randomUUID(), "First", steps),
                        new TaskDefinition(UUID.randomUUID(), "Second", steps)),
                List.of(), List.of(), List.of());
        var store = new ConfigStore(directory.resolve("menu.json"));
        store.save(store.loadOrReset().revision(), config);
        return new V2ControlServiceImpl(store, List::of);
    }

    @Test
    void savedTasksRemainVisibleAndCannotRun() {
        var controls = controls();
        var tasks = TaskMenuData.read(controls, Page.TASKS);
        assertEquals(2, tasks.size());
        assertTrue(tasks.getFirst().matches(" fIrSt "));
        assertFalse(tasks.getLast().matches("FIRST"));
        assertTrue(tasks.getFirst().command().closesMenu());
        for (var task : tasks) {
            var failure = assertThrows(IllegalStateException.class, () -> task.command().execute(controls));
            assertTrue(failure.getMessage().contains("尚未接入"));
        }
        assertTrue(TaskMenuData.read(controls, Page.INDEX).isEmpty());
        assertTrue(TaskMenuData.read(controls, Page.HISTORY).isEmpty());
        var idle = TaskMenuData.summarize(controls);
        assertEquals(0, idle.activeCount());
        assertEquals(0, idle.queuedCount());
        assertEquals(2, TaskMenuData.read(controls, Page.TASKS).size());
    }

    @Test
    void rejectsEatingListenerWithoutChangingItsSettings() {
        var controls = controls();
        var settings = new AutoEatTask.Settings("Eat", "minecraft:bread", null, 10, 5, false);
        controls.saveAutoEatTask(null, controls.tasks().revision(), settings);
        var tasks = TaskMenuData.read(controls, Page.TASKS);
        assertEquals(3, tasks.size());
        assertEquals("enable", tasks.getFirst().command().label());
        assertFalse(tasks.getFirst().command().closesMenu());
        assertThrows(IllegalStateException.class, () -> tasks.getFirst().command().execute(controls));
        assertTrue(TaskMenuData.read(controls, Page.TRIGGERS).isEmpty());
        assertFalse(controls.autoEatTasks().items().getFirst().settings().enabled());
    }

    @Test
    void savingAScheduleDoesNotEnableRefresh() {
        var controls = controls();
        var region = controls.createRegion(new RegionRequest("Stock", 0, 64, 0, 3, 64, 3))
                .regions().getFirst();
        var steps = List.of(new TaskStepRequest(null, "REFRESH_CONTAINER_CACHE",
                Map.of("targetRef", "region:" + region.id())));
        var hourly = new TaskSchedule(TaskSchedule.Mode.INTERVAL, null, null, 60, null);
        controls.createTask(new TaskRequest("Refresh", TaskPriority.NORMAL,
                false, steps, null, null, false, false, null, null, hourly));
        var refresh = TaskMenuData.read(controls, Page.TASKS).getLast();
        assertEquals("enable", refresh.command().label());
        assertFalse(refresh.command().closesMenu());
        assertThrows(IllegalStateException.class, () -> refresh.command().execute(controls));
        assertTrue(controls.tasks().enabledSchedules().isEmpty());
        assertTrue(TaskMenuData.read(controls, Page.INDEX).isEmpty());
        assertTrue(TaskMenuData.read(controls, Page.TRIGGERS).isEmpty());
    }

    @Test
    void menuSectionsAndPagesHaveLabelsInBothLanguages() throws IOException {
        for (String language : new String[] {"zh_cn", "en_us"}) {
            String file = "/assets/stowling/lang/" + language + ".json";
            try (var input = getClass().getResourceAsStream(file)) {
                assertNotNull(input);
                var reader = new InputStreamReader(input, StandardCharsets.UTF_8);
                var labels = JsonParser.parseReader(reader).getAsJsonObject();
                assertTrue(labels.has("key.stowling.open_menu"));
                assertTrue(labels.has("key.category.stowling.menu"));
                for (var section : ConsoleSection.values()) {
                    assertTrue(labels.has("menu.stowling." + section.key()));
                }
                for (var page : Page.values()) {
                    assertTrue(labels.has("menu.stowling." + page.key()));
                    assertTrue(labels.has("menu.stowling.empty." + page.key()));
                }
                assertTrue(labels.has("menu.stowling.startup_issues_heading"));
                assertTrue(labels.has("menu.stowling.force_stop"));
                assertTrue(labels.has("menu.stowling.verify_retry"));
                assertTrue(labels.has("menu.stowling.skip_interruption"));
                assertTrue(labels.has("menu.stowling.export_run"));
                assertTrue(labels.has("menu.stowling.export_archive"));
                assertTrue(labels.has("menu.stowling.state.config_invalid"));
            }
        }
    }
}
