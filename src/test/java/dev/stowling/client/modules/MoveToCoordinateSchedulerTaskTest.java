package dev.stowling.client.modules;

import com.stowling.modules.container.ContainerController;
import com.stowling.modules.inventory.InventoryController;
import com.stowling.modules.movement.MovementState;
import com.stowling.modules.movement.MovementController;
import com.stowling.modules.scan.AreaScanController;
import com.stowling.modules.scheduler.PreemptionMode;
import com.stowling.modules.scheduler.SchedulerController;
import com.stowling.modules.scheduler.SchedulerServices;
import com.stowling.modules.scheduler.SchedulerTask;
import com.stowling.modules.scheduler.SchedulerTaskContext;
import com.stowling.modules.scheduler.SchedulerTaskRequest;
import com.stowling.modules.scheduler.SchedulerTaskStatus;
import com.stowling.modules.scheduler.TaskPriority;
import com.stowling.modules.scheduler.TaskProgress;
import com.stowling.modules.scheduler.TaskResource;
import com.stowling.modules.scheduler.TaskStep;
import com.stowling.modules.shulker.ShulkerController;
import com.stowling.modules.warehouse.Warehouse;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MoveToCoordinateSchedulerTaskTest {
    private static final Identifier OVERWORLD = Identifier.parse("minecraft:overworld");
    private static final MoveToCoordinateParameters TARGET = new MoveToCoordinateParameters(
            new BlockPos(10, 63, -5), OVERWORLD, false, "家门口");

    @Test
    void reachesTargetWithOneStartAndChineseSuccessSummary() {
        var access = new FakeAccess();
        var task = createTask(access, TARGET, PreemptionMode.INTERRUPT);
        var context = context();

        assertEquals(TaskStep.Status.RUNNING, task.tick(context).status());
        assertTrue(access.starts.getFirst());
        access.completeOnPoll = true;
        assertEquals(TaskStep.success("已到达 家门口"), task.tick(context));
        assertEquals(List.of(true, false), access.starts);
        assertEquals(1, access.moveRequests);
    }

    @Test
    void passesInteractionModeToMovementAccess() {
        var access = new FakeAccess();
        var target = new MoveToCoordinateParameters(new BlockPos(3, 64, 4), OVERWORLD, true, "箱子");
        var task = createTask(access, target, PreemptionMode.INTERRUPT);

        task.tick(context());

        assertTrue(access.moveToContainers.getFirst());
    }

    @Test
    void exposesMovementFailureReason() {
        var access = new FakeAccess();
        access.nextState = MovementState.failedOrCancelled("找不到路");
        var task = createTask(access, TARGET, PreemptionMode.INTERRUPT);

        assertEquals(TaskStep.failed("无法前往 家门口：找不到路"), task.tick(context()));
    }

    @Test
    void ordinaryHigherPriorityTaskDoesNotInterruptMovement() {
        var access = new FakeAccess();
        var movement = createTask(access, TARGET, PreemptionMode.INTERRUPT);
        var scheduler = new SchedulerController(new DummyServices());
        scheduler.submit(movement);
        scheduler.tick();

        var urgent = new ScriptedTask("urgent", TaskPriority.URGENT, PreemptionMode.INTERRUPT);
        scheduler.submit(urgent);
        scheduler.tick();
        assertEquals(0, urgent.steps);
        assertEquals(1, access.moveRequests);

        access.completeOnPoll = true;
        scheduler.tick();
        scheduler.tick();
        assertEquals(1, urgent.steps);
    }

    @Test
    void pauseTaskCancelsAndThenRestartsMovementAfterResume() {
        var access = new FakeAccess();
        var movement = createTask(access, TARGET, PreemptionMode.INTERRUPT);
        var scheduler = new SchedulerController(new DummyServices());
        scheduler.submit(movement);
        scheduler.tick();

        scheduler.submit(new ScriptedTask("eat", TaskPriority.URGENT, PreemptionMode.PAUSE));
        scheduler.tick();
        assertEquals(1, access.cancelCount);
        assertEquals(1, access.moveRequests);
        scheduler.tick();
        scheduler.tick();
        assertEquals(2, access.moveRequests);
        assertTrue(access.starts.get(1));

        access.completeOnPoll = true;
        scheduler.tick();
        assertEquals(SchedulerTaskStatus.SUCCESS,
                scheduler.getState().lastFinished().orElseThrow().status());
    }

    @Test
    void manualCancelAndDeadlineExpiryCancelMovement() {
        var access = new FakeAccess();
        var scheduler = new SchedulerController(new DummyServices());
        var task = createTask(access, TARGET, PreemptionMode.INTERRUPT);
        scheduler.submit(task);
        scheduler.tick();
        scheduler.cancel(task.id());
        assertEquals(1, access.cancelCount);

        var expiredAccess = new FakeAccess();
        var expiredRequest = new SchedulerTaskRequest("expired", MoveToCoordinateSchedulerTask.TYPE,
                TaskPriority.NORMAL, Set.of(TaskResource.MOVEMENT), OptionalLong.of(1), TARGET,
                PreemptionMode.INTERRUPT);
        var expired = new MoveToCoordinateSchedulerTask(expiredRequest, expiredAccess);
        scheduler = new SchedulerController(new DummyServices());
        scheduler.submit(expired);
        scheduler.tick();
        scheduler.tick();
        assertEquals(1, expiredAccess.cancelCount);
    }

    private static MoveToCoordinateSchedulerTask createTask(FakeAccess access,
            MoveToCoordinateParameters parameters, PreemptionMode mode) {
        return new MoveToCoordinateSchedulerTask(new SchedulerTaskRequest(
                "move-1", MoveToCoordinateSchedulerTask.TYPE, TaskPriority.NORMAL,
                Set.of(TaskResource.MOVEMENT), parameters, mode), access);
    }

    private static SchedulerTaskContext context() {
        return new SchedulerTaskContext(new DummyServices(), 1);
    }

    private static final class FakeAccess implements MoveToCoordinateAccess {
        private final List<Boolean> starts = new ArrayList<>();
        private final List<Boolean> moveToContainers = new ArrayList<>();
        private int moveRequests;
        private int cancelCount;
        private boolean completeOnPoll;
        private MovementState nextState = MovementState.inProgress();

        @Override
        public MovementState moveTo(BlockPos target, Identifier dimension, boolean moveToContainer,
                boolean start) {
            starts.add(start);
            moveToContainers.add(moveToContainer);
            if (start) {
                moveRequests++;
                return nextState;
            }
            return completeOnPoll ? MovementState.success() : MovementState.inProgress();
        }

        @Override
        public void cancelMove() {
            cancelCount++;
        }
    }

    private static final class ScriptedTask implements SchedulerTask {
        private final String id;
        private final TaskPriority priority;
        private final PreemptionMode mode;
        private int steps;

        private ScriptedTask(String id, TaskPriority priority, PreemptionMode mode) {
            this.id = id;
            this.priority = priority;
            this.mode = mode;
        }

        @Override public String id() { return id; }
        @Override public TaskPriority priority() { return priority; }
        @Override public Set<TaskResource> resources() { return Set.of(TaskResource.INVENTORY); }
        @Override public PreemptionMode preemptionMode() { return mode; }
        @Override public TaskProgress progress() { return new TaskProgress("script", steps, 1, null); }
        @Override public TaskStep tick(SchedulerTaskContext context) {
            steps++;
            return TaskStep.success("done");
        }
    }

    private static final class DummyServices implements SchedulerServices {
        @Override public InventoryController inventory() { return null; }
        @Override public MovementController movement() { return null; }
        @Override public AreaScanController scan() { return null; }
        @Override public ContainerController container() { return null; }
        @Override public ShulkerController shulker() { return null; }
        @Override public Warehouse warehouse() { return null; }
        @Override public void tick() { }
    }
}

