package dev.stowling.v2.runtime;

import com.stowling.modules.scheduler.SchedulerState;
import com.stowling.modules.scheduler.SchedulerSubmissionResult;
import com.stowling.modules.scheduler.SchedulerTaskSnapshot;
import com.stowling.modules.scheduler.SchedulerTaskStatus;
import com.stowling.modules.scheduler.TaskProgress;
import dev.stowling.v2.control.SyncVersionTracker;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskSchedule;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskTriggerDefinition;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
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
        assertEquals(TaskActivityLog.Kind.RESULT, runs.runs().activity().getLast().kind());
        assertTrue(runs.clearHistory().runs().isEmpty());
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
        for (int i = 0; i < 51; i++) {
            scheduler.status = i == 50 ? SchedulerTaskStatus.EXPIRED : SchedulerTaskStatus.PARTIAL;
            runs.submit(AppConfig.empty(), task, null);
            runs.tick();
        }
        var history = runs.runs().runs();
        assertEquals(50, history.size());
        assertEquals(TaskRunState.FAILED, history.getFirst().state());
        assertEquals(TaskRunState.SUCCEEDED, history.getLast().state());
        assertEquals("摘要", history.getLast().message());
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

    private static final class FakeScheduler extends Clock implements TaskSchedulerPort {
        private Instant time = Instant.EPOCH;
        private int submitted;
        private int cancelled;
        private int ticks;
        private UUID current;
        private SchedulerTaskStatus status = SchedulerTaskStatus.RUNNING;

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
            var snapshot = new SchedulerTaskSnapshot(current.toString(), status,
                    com.stowling.modules.scheduler.TaskPriority.NORMAL, Set.of(),
                    new TaskProgress("刷新", 2, 3, null), "摘要");
            if (status == SchedulerTaskStatus.RUNNING) {
                return new SchedulerState(ticks, Optional.of(snapshot), List.of(),
                        Optional.empty());
            }
            current = null;
            return new SchedulerState(ticks, Optional.empty(), List.of(), Optional.of(snapshot));
        }
    }
}
