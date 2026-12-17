package dev.stowling.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.client.menu.TaskMenuData.Page;
import dev.stowling.domain.BlockPosition;
import dev.stowling.schedule.StopOutcome;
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
import dev.stowling.v2.runtime.TaskRunManager;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
    void startsAndCancelsSavedTasksWithoutStartingAWebPanel() {
        var controls = controls();
        var tasks = TaskMenuData.read(controls, Page.TASKS);
        assertEquals(2, tasks.size());
        assertTrue(tasks.getFirst().matches(" fIrSt "));
        assertFalse(tasks.getLast().matches("FIRST"));
        assertTrue(tasks.getFirst().command().closesMenu());
        tasks.forEach(task -> task.command().execute(controls));
        var active = TaskMenuData.read(controls, Page.INDEX);
        assertEquals(2, active.size());
        assertEquals("First", active.getFirst().name());
        assertNotNull(active.getFirst().runId());
        assertEquals("QUEUED", active.getLast().state());
        assertEquals("cancel", active.getLast().command().label());
        assertFalse(active.getLast().command().closesMenu());
        active.getLast().command().execute(controls);
        assertEquals(1, TaskMenuData.read(controls, Page.INDEX).size());
        assertTrue(TaskMenuData.read(controls, Page.HISTORY).stream()
                .anyMatch(row -> row.state().equals("CANCELLED") && row.command() == null));
        assertFalse(TaskMenuData.read(controls, Page.LOG).isEmpty());
        active.getFirst().command().execute(controls);
        assertTrue(controls.taskRuns().runs().stream()
                .noneMatch(run -> run.state().name().equals("RUNNING")));
    }

    @Test
    void summarizesOverviewAndExportsRunDiagnostics() throws IOException {
        var controls = controls();
        var idle = TaskMenuData.summarize(controls);
        assertEquals(0, idle.activeCount());
        assertEquals(0, idle.queuedCount());

        var tasks = TaskMenuData.read(controls, Page.TASKS);
        tasks.forEach(task -> task.command().execute(controls));

        var running = TaskMenuData.summarize(controls);
        assertNotNull(running.activeRun());
        assertEquals("First", running.activeRun().taskName());
        assertEquals(2, running.activeCount());
        assertEquals(1, running.queuedCount());
        assertNotNull(running.latestRunId());

        var detail = TaskMenuData.readRunDetail(controls, running.latestRunId());
        assertNotNull(detail.run());
        assertEquals("First", detail.run().taskName());

        var exportDir = directory.resolve("exports");
        var exported = TaskMenuData.exportRunLog(controls, running.latestRunId(), exportDir);
        assertTrue(Files.isRegularFile(exported));
        String content = Files.readString(exported, StandardCharsets.UTF_8);
        assertTrue(content.contains("First"));
        assertTrue(content.contains(running.latestRunId().toString()));
    }

    @Test
    void togglesTheExistingEatingListenerWithoutClosingMenu() {
        var controls = controls();
        var settings = new AutoEatTask.Settings("Eat", "minecraft:bread", null, 10, 5, false);
        controls.saveAutoEatTask(null, controls.tasks().revision(), settings);
        var tasks = TaskMenuData.read(controls, Page.TASKS);
        assertEquals(3, tasks.size());
        assertEquals("enable", tasks.getFirst().command().label());
        assertFalse(tasks.getFirst().command().closesMenu());
        tasks.getFirst().command().execute(controls);
        assertTrue(controls.autoEatTasks().items().getFirst().settings().enabled());
        assertFalse(TaskMenuData.read(controls, Page.TRIGGERS).isEmpty());
        var running = TaskMenuData.read(controls, Page.TASKS).getFirst();
        assertEquals("disable", running.command().label());
        assertFalse(running.command().closesMenu());
        running.command().execute(controls);
        assertFalse(controls.autoEatTasks().items().getFirst().settings().enabled());
    }

    @Test
    void enablingScheduledRefreshKeepsItScheduledInsteadOfStartingImmediately() {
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
        refresh.command().execute(controls);
        assertTrue(TaskMenuData.read(controls, Page.INDEX).isEmpty());
        assertNotNull(TaskMenuData.read(controls, Page.TRIGGERS).getFirst().time());
        var scheduled = TaskMenuData.read(controls, Page.TASKS).getLast();
        assertEquals("SCHEDULED", scheduled.state());
        scheduled.command().execute(controls);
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
