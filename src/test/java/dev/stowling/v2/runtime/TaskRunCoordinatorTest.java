package dev.stowling.v2.runtime;

import com.stowling.modules.scheduler.SchedulerState;
import com.stowling.modules.scheduler.SchedulerSubmissionResult;
import com.stowling.modules.scheduler.SchedulerTaskSnapshot;
import com.stowling.modules.scheduler.SchedulerTaskStatus;
import com.stowling.modules.scheduler.TaskProgress;
import dev.stowling.v2.control.SyncVersionTracker;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AutoEatOptions;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskFlowTemplates;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskSchedule;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskTriggerDefinition;
import dev.stowling.v2.model.TaskTriggerType;
import dev.stowling.v2.runtime.TaskActivityLog.Kind;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskRunCoordinatorTest {
    private final FakeScheduler scheduler = new FakeScheduler();
    private final SyncVersionTracker versions = new SyncVersionTracker();
    private final TaskRunCoordinator runs = new TaskRunCoordinator(scheduler, () -> true,
            scheduler, versions);
    private final TaskDefinition task = new TaskDefinition(UUID.randomUUID(), "刷新",
            TaskPriority.NORMAL, false, List.of(TaskStep.action(UUID.randomUUID(),
                    ContainerCacheRefresh.MODULE,
                    Map.of("targetRef", "region:" + UUID.randomUUID()))));

    @Test
    void clientThreadDrainsCommandsAndDoesNotPublishUnchangedProgress() {
        var run = runs.submit(AppConfig.empty(), task, TaskPriority.URGENT);
        assertEquals(0, scheduler.submitted);
        assertEquals(TaskRunState.QUEUED, runs.runs().queue().getFirst().state());
        runs.tick();
        assertEquals(1, scheduler.submitted);
        assertEquals(1, scheduler.ticks);
        assertEquals(2, runs.runs().runs().getFirst().completedSteps());
        long version = versions.version(SyncVersionTracker.Domain.RUNTIME);
        runs.tick();
        assertEquals(version, versions.version(SyncVersionTracker.Domain.RUNTIME));
        runs.cancel(run.runId(), true);
        assertEquals(TaskRunState.INTERRUPTING, runs.state(task.id()));
        assertEquals(0, scheduler.cancelled);
        runs.tick();
        assertEquals(1, scheduler.cancelled);
        assertEquals(TaskRunState.CANCELLED, runs.runs().runs().getFirst().state());
        var activity = runs.runs().activity();
        assertEquals(List.of(Kind.START, Kind.STAGE, Kind.WARNING, Kind.RESULT),
                activity.stream().map(TaskActivityLog.Entry::kind).toList());
        assertEquals(TaskRunState.INTERRUPTING, activity.get(2).state());
        assertEquals(TaskRunState.CANCELLED, activity.getLast().state());
        assertTrue(runs.clearHistory().runs().isEmpty());
        assertTrue(runs.runs().activity().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 100})
    void keepsOneLiveStageAndReplacesItWithTheResult(int total) {
        var run = runs.submit(AppConfig.empty(), task, null);
        var start = runs.runs().activity().getFirst();
        for (int done = 0; done < total; done++) {
            for (String action : List.of("前往容器", "读取容器")) {
                int percent = (int) Math.round(done * 100.0 / total);
                assertProgress(action, done, total,
                        action + " · " + done + " / " + total + "（" + percent + "%）");
            }
        }
        assertProgress("刷新完成", total, total, "刷新完成 · " + total + " / " + total + "（100%）");
        var lastStage = runs.runs().activity().getLast();
        long version = versions.version(SyncVersionTracker.Domain.RUNTIME);
        scheduler.status = SchedulerTaskStatus.SUCCESS;
        scheduler.reason = "刷新完成：刷新" + total + "个";
        scheduler.time = scheduler.time.plusMillis(50);
        runs.tick();

        var activity = runs.runs().activity();
        assertEquals(2, activity.size());
        assertEquals(start, activity.getFirst());
        var result = activity.getLast();
        assertEquals(run.runId(), result.runId());
        assertEquals(Kind.RESULT, result.kind());
        assertEquals(TaskRunState.SUCCEEDED, result.state());
        assertEquals(scheduler.reason, result.message());
        assertTrue(result.id() > lastStage.id());
        assertTrue(result.time().isAfter(lastStage.time()));
        assertTrue(versions.version(SyncVersionTracker.Domain.RUNTIME) > version);
    }

    private void assertProgress(String phase, int done, int total, String expected) {
        var previous = runs.runs().activity().getLast();
        long version = versions.version(SyncVersionTracker.Domain.RUNTIME);
        scheduler.time = scheduler.time.plusMillis(50);
        scheduler.progress = new TaskProgress(phase, done, total, null);
        runs.tick();

        var response = runs.runs();
        var snapshot = response.runs().getFirst();
        assertEquals(phase, snapshot.message());
        assertEquals(done, snapshot.completedSteps());
        assertEquals(Math.max(0, total), snapshot.totalSteps());
        assertEquals(2, response.activity().size());
        assertEquals(Kind.START, response.activity().getFirst().kind());
        var stage = response.activity().getLast();
        assertEquals(snapshot.runId(), stage.runId());
        assertEquals(Kind.STAGE, stage.kind());
        assertEquals(TaskRunState.RUNNING, stage.state());
        assertEquals(expected, stage.message());
        assertTrue(stage.id() > previous.id());
        assertTrue(stage.time().isAfter(previous.time()));
        assertEquals(snapshot.updatedAt(), stage.time());
        assertTrue(versions.version(SyncVersionTracker.Domain.RUNTIME) > version);
    }

    @Test
    void publishesChangesToCountsAloneAndOmitsUnknownTotals() {
        runs.submit(AppConfig.empty(), task, null);
        assertProgress("处理", 0, 0, "处理");
        assertProgress("处理", 1, -1, "处理");
        assertProgress("处理", 1, 3, "处理 · 1 / 3（33%）");
        assertProgress("处理", 2, 3, "处理 · 2 / 3（67%）");
        assertProgress("处理", 2, 8, "处理 · 2 / 8（25%）");
    }

    @Test
    void replacingAnEarlierRunsStageAndClearingHistoryPreserveTheOtherRun() {
        var first = runs.submit(AppConfig.empty(), task, null);
        runs.tick();
        var second = runs.submit(AppConfig.empty(), task, null);
        runs.tick();
        var secondEvents = runs.runs().activity().subList(2, 4);
        assertTrue(secondEvents.stream().allMatch(event -> event.runId().equals(second.runId())));

        scheduler.current = first.runId();
        scheduler.progress = new TaskProgress("处理", 3, 3, null);
        runs.tick();
        var updated = runs.runs().activity();
        assertEquals(4, updated.size());
        assertEquals(secondEvents, updated.subList(1, 3));
        assertEquals(first.runId(), updated.getLast().runId());
        assertTrue(updated.getLast().id() > secondEvents.getLast().id());

        scheduler.status = SchedulerTaskStatus.SUCCESS;
        runs.tick();
        assertEquals(secondEvents, runs.clearHistory().activity());
    }

    @Test
    void pauseAndResumeSeparateProgressSegmentsAndFailureClosesOnlyTheLastOne() {
        runs.submit(AppConfig.empty(), task, null);
        runs.tick();
        var firstStage = runs.runs().activity().getLast();
        scheduler.status = SchedulerTaskStatus.PAUSED;
        scheduler.reason = "等待资源";
        runs.tick();
        var pause = runs.runs().activity().getLast();
        assertEquals(Kind.PAUSE, pause.kind());
        assertEquals(TaskRunState.WAITING, pause.state());
        assertEquals("等待资源", pause.message());

        scheduler.status = SchedulerTaskStatus.RUNNING;
        scheduler.reason = null;
        runs.tick();
        scheduler.progress = new TaskProgress("继续处理", 3, 3, null);
        runs.tick();
        var resumed = runs.runs().activity();
        assertEquals(List.of(Kind.START, Kind.STAGE, Kind.PAUSE, Kind.RESUME, Kind.STAGE),
                resumed.stream().map(TaskActivityLog.Entry::kind).toList());
        assertEquals(firstStage, resumed.get(1));
        assertEquals(pause, resumed.get(2));
        assertEquals("继续处理 · 3 / 3（100%）", resumed.getLast().message());

        scheduler.status = SchedulerTaskStatus.FAILED;
        scheduler.reason = "操作失败";
        runs.tick();
        var finished = runs.runs().activity();
        assertEquals(resumed.subList(0, 4), finished.subList(0, 4));
        assertEquals(5, finished.size());
        assertEquals(Kind.RESULT, finished.getLast().kind());
        assertEquals(TaskRunState.FAILED, finished.getLast().state());
        assertEquals("操作失败", finished.getLast().message());
    }

    @Test
    void cancellingBeforeFirstTickDoesNotStartTheTask() {
        var run = runs.submit(AppConfig.empty(), task, null);
        runs.cancel(run.runId(), false);
        runs.tick();
        assertEquals(0, scheduler.submitted);
        assertEquals(0, scheduler.cancelled);
        assertEquals(TaskRunState.CANCELLED, runs.runs().runs().getFirst().state());
    }

    @Test
    void mapsResultsAndKeepsFiftyNewestRuns() {
        for (int i = 0; i < 101; i++) {
            scheduler.status = i == 100 ? SchedulerTaskStatus.EXPIRED : SchedulerTaskStatus.PARTIAL;
            runs.submit(AppConfig.empty(), task, null);
            runs.tick();
        }
        var history = runs.runs().runs();
        assertEquals(50, history.size());
        assertEquals(TaskRunState.FAILED, history.getFirst().state());
        assertEquals(TaskRunState.SUCCEEDED, history.getLast().state());
        assertEquals("摘要", history.getLast().message());
        assertEquals(200, runs.runs().activity().size());
        assertEquals(3, runs.runs().activity().getFirst().id());
    }

    @Test
    void waitsForIdleAndAdvancesFromAnchor() {
        var interval = new TaskSchedule(TaskSchedule.Mode.INTERVAL, null, null, 5, 0L);
        var trigger = TaskTriggerDefinition.scheduled(UUID.randomUUID(), "定时", task.id(),
                interval);
        runs.configure(new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(task),
                List.of(), List.of(), List.of(trigger), List.of(), List.of()));
        assertEquals(Instant.ofEpochSecond(300), runs.runs().triggers().getFirst().nextAt());
        var manual = runs.submit(AppConfig.empty(), task, null);
        scheduler.time = Instant.ofEpochSecond(610);
        runs.tick();
        assertEquals(1, scheduler.submitted);
        runs.cancel(manual.runId(), false);
        runs.tick();
        assertEquals(2, scheduler.submitted);
        assertEquals(Instant.ofEpochSecond(900), runs.nextAt(task.id()));
        runs.leaveWorld();
        assertEquals(2, scheduler.cancelled);
        assertEquals("IDLE", runs.status());
        var daily = new TaskSchedule(TaskSchedule.Mode.DAILY, "08:00", "Asia/Shanghai",
                null, null);
        assertEquals(Instant.ofEpochSecond(86400), TaskRunCoordinator.nextAt(daily, Instant.EPOCH));
    }

    @Test
    void foodListenerTriggersEvenWhileAnotherTaskRunsAndRespectsInterval() {
        var eatId = UUID.randomUUID();
        var eatTask = new TaskDefinition(eatId, "自动进食", TaskPriority.URGENT, false,
                TaskFlowTemplates.scheduledEating(null, "minecraft:bread", 16, 64),
                null, null, false, false, null, null,
                new AutoEatOptions(false, null, 64, null, true, null, false));
        var trigger = new TaskTriggerDefinition(UUID.randomUUID(), "自动进食",
                TaskTriggerType.FOOD_LEVEL_AT_OR_BELOW, eatId, TaskPriority.URGENT,
                100, 100, null, null, 16, null, null, null, null);
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(),
                List.of(task, eatTask), List.of(), List.of(), List.of(trigger),
                List.of(), List.of(), dev.stowling.v2.model.CoordinateCatalog.EMPTY);
        runs.configure(config);
        runs.submit(config, task, TaskPriority.NORMAL);

        scheduler.foodLevel = OptionalInt.of(18);
        runs.tick();
        assertEquals(1, scheduler.submitted);
        assertEquals(1, runs.runs().triggers().size());

        scheduler.foodLevel = OptionalInt.of(14);
        scheduler.time = scheduler.time.plusSeconds(2);
        runs.tick();
        assertEquals(1, scheduler.submitted);

        scheduler.time = scheduler.time.plusSeconds(4);
        runs.tick();
        assertEquals(2, scheduler.submitted);
    }

    @Test
    void droppedItemListenerTriggersPickupTaskAtConfiguredInterval() {
        var pickupId = UUID.randomUUID();
        var coordinateId = UUID.randomUUID();
        var pickup = new TaskDefinition(pickupId, "拾取", TaskPriority.NORMAL, false,
                List.of(TaskStep.action(UUID.randomUUID(), dev.stowling.v2.config.ConfigValidator.DROPPED_ITEM_PICKUP,
                        Map.of("areaRef", "coordinate:" + coordinateId,
                                "cacheLocationRef", "coordinate:" + coordinateId))));
        var trigger = TaskTriggerDefinition.droppedItems(UUID.randomUUID(), "掉落监听", pickupId,
                TaskPriority.NORMAL, 100, 100, coordinateId, null);
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(pickup),
                List.of(), List.of(), List.of(trigger), List.of(), List.of());
        scheduler.droppedItems = true;
        runs.configure(config);
        runs.tick();
        assertEquals(1, scheduler.submitted);
    }

    @Test
    void failedPickupDisablesListenerAndStopsRepeatingRuns() {
        var pickupId = UUID.randomUUID();
        var coordinateId = UUID.randomUUID();
        var pickup = new TaskDefinition(pickupId, "掉落物拾取", TaskPriority.NORMAL, false,
                List.of(TaskStep.action(UUID.randomUUID(), dev.stowling.v2.config.ConfigValidator.DROPPED_ITEM_PICKUP,
                        Map.of("areaRef", "coordinate:" + coordinateId,
                                "cacheLocationRef", "coordinate:" + coordinateId))));
        var trigger = TaskTriggerDefinition.droppedItems(UUID.randomUUID(), "掉落监听", pickupId,
                TaskPriority.NORMAL, 100, 100, coordinateId, null);
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(pickup),
                List.of(), List.of(), List.of(trigger), List.of(), List.of());
        var disabled = new java.util.ArrayList<UUID>();
        runs.setOnPickupTaskFailed(disabled::add);
        runs.configure(config);

        scheduler.droppedItems = true;
        scheduler.status = SchedulerTaskStatus.FAILED;
        scheduler.reason = "无法到达检测范围内的全部 5 个掉落物";
        runs.tick();

        assertEquals(1, scheduler.submitted);
        assertEquals(List.of(pickupId), disabled);
        assertTrue(runs.runs().triggers().isEmpty());
        assertEquals(TaskRunState.FAILED, runs.runs().runs().getFirst().state());

        scheduler.time = scheduler.time.plusSeconds(30);
        runs.tick();
        assertEquals(1, scheduler.submitted);
    }

    @Test
    void failedAutoEatDisablesListenerAndStopsRepeatingLogs() {
        var eatId = UUID.randomUUID();
        var eatTask = new TaskDefinition(eatId, "自动进食", TaskPriority.URGENT, false,
                TaskFlowTemplates.scheduledEating(null, "minecraft:bread", 16, 64),
                null, null, false, false, null, null,
                new AutoEatOptions(false, null, 64, null, true, null, true));
        var trigger = new TaskTriggerDefinition(UUID.randomUUID(), "自动进食",
                TaskTriggerType.FOOD_LEVEL_AT_OR_BELOW, eatId, TaskPriority.URGENT,
                40, 40, null, null, 16, null, null, null, null);
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(),
                List.of(eatTask), List.of(), List.of(), List.of(trigger),
                List.of(), List.of(), dev.stowling.v2.model.CoordinateCatalog.EMPTY);
        var disabled = new java.util.ArrayList<UUID>();
        runs.setOnFoodTaskFailed(disabled::add);
        runs.configure(config);

        scheduler.foodLevel = OptionalInt.of(10);
        scheduler.status = SchedulerTaskStatus.FAILED;
        scheduler.reason = "背包中没有已锁定的目标食物（未开启自动补给），已自动关闭监听";
        runs.tick();

        assertEquals(1, scheduler.submitted);
        assertEquals(List.of(eatId), disabled);
        assertTrue(runs.runs().triggers().isEmpty());
        assertEquals(TaskRunState.FAILED, runs.runs().runs().getFirst().state());

        scheduler.time = scheduler.time.plusSeconds(10);
        runs.tick();
        scheduler.time = scheduler.time.plusSeconds(10);
        runs.tick();
        assertEquals(1, scheduler.submitted);
    }

    private static final class FakeScheduler extends Clock implements TaskSchedulerPort {
        private Instant time = Instant.EPOCH;
        private int submitted;
        private int cancelled;
        private int ticks;
        private UUID current;
        private OptionalInt foodLevel = OptionalInt.empty();
        private boolean droppedItems;
        private SchedulerTaskStatus status = SchedulerTaskStatus.RUNNING;
        private TaskProgress progress = new TaskProgress("刷新", 2, 3, null);
        private String reason;

        @Override
        public OptionalInt playerFoodLevel() {
            return foodLevel;
        }

        @Override
        public boolean hasDroppedItems(AppConfig config, TaskTriggerDefinition trigger) {
            return droppedItems;
        }

        @Override
        public Instant instant() {
            return time;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(time, zone);
        }

        @Override
        public SchedulerSubmissionResult submit(AppConfig config, TaskDefinition task,
                TaskRunSnapshot run) {
            submitted++;
            current = run.runId();
            return new SchedulerSubmissionResult(SchedulerSubmissionResult.Status.ACCEPTED, null);
        }

        @Override
        public void cancel(UUID runId) {
            assertEquals(current, runId);
            current = null;
            cancelled++;
        }

        @Override
        public SchedulerState advance() {
            ticks++;
            if (current == null) {
                return new SchedulerState(ticks, Optional.empty(), List.of(), Optional.empty());
            }
            boolean pending = status == SchedulerTaskStatus.PAUSED
                    || status == SchedulerTaskStatus.QUEUED;
            boolean finished = !pending && status != SchedulerTaskStatus.RUNNING;
            var snapshot = new SchedulerTaskSnapshot(current.toString(), status,
                    com.stowling.modules.scheduler.TaskPriority.NORMAL, Set.of(), progress,
                    finished && reason == null ? "摘要" : reason);
            if (pending) {
                return new SchedulerState(ticks, Optional.empty(), List.of(snapshot), Optional.empty());
            }
            if (status == SchedulerTaskStatus.RUNNING) {
                return new SchedulerState(ticks, Optional.of(snapshot), List.of(),
                        Optional.empty());
            }
            current = null;
            return new SchedulerState(ticks, Optional.empty(), List.of(), Optional.of(snapshot));
        }
    }
}
