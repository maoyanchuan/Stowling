package dev.stowling.client.modules;

import com.stowling.modules.movement.MovementState;
import com.stowling.modules.movement.MovementStatus;
import com.stowling.modules.scheduler.InterruptCause;
import com.stowling.modules.scheduler.InterruptDecision;
import com.stowling.modules.scheduler.PreemptionMode;
import com.stowling.modules.scheduler.SchedulerServices;
import com.stowling.modules.scheduler.SchedulerTask;
import com.stowling.modules.scheduler.SchedulerTaskContext;
import com.stowling.modules.scheduler.SchedulerTaskFactory;
import com.stowling.modules.scheduler.SchedulerTaskRequest;
import com.stowling.modules.scheduler.TaskPriority;
import com.stowling.modules.scheduler.TaskProgress;
import com.stowling.modules.scheduler.TaskResource;
import com.stowling.modules.scheduler.TaskStep;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;

public final class MoveToCoordinateSchedulerTask implements SchedulerTask {
    public static final String TYPE = "move_to_coordinate";
    private static final Set<TaskResource> RESOURCES = Set.of(TaskResource.MOVEMENT);

    private enum Phase {
        MOVING,
        DONE
    }

    private final String id;
    private final TaskPriority priority;
    private final OptionalLong deadlineTick;
    private final PreemptionMode preemptionMode;
    private final MoveToCoordinateParameters parameters;
    private final MoveToCoordinateAccess access;
    private Phase phase = Phase.MOVING;
    private boolean movementStarted;
    private boolean arrived;

    public MoveToCoordinateSchedulerTask(SchedulerTaskRequest request, SchedulerServices services) {
        this(request, new MoveToCoordinateAccess.Shared(services));
    }

    MoveToCoordinateSchedulerTask(SchedulerTaskRequest request, MoveToCoordinateAccess access) {
        Objects.requireNonNull(request, "request");
        if (!(request.parameters() instanceof MoveToCoordinateParameters value)) {
            throw new IllegalArgumentException("移动任务参数类型不正确");
        }
        this.id = request.id();
        this.priority = request.priority();
        this.deadlineTick = request.deadlineTick();
        this.preemptionMode = request.preemptionMode();
        this.parameters = value;
        this.access = Objects.requireNonNull(access, "access");
    }

    public static SchedulerTaskFactory factory() {
        return new SchedulerTaskFactory() {
            @Override
            public String type() {
                return TYPE;
            }

            @Override
            public SchedulerTask create(SchedulerTaskRequest request, SchedulerServices services) {
                return new MoveToCoordinateSchedulerTask(request, services);
            }
        };
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public TaskPriority priority() {
        return priority;
    }

    @Override
    public Set<TaskResource> resources() {
        return RESOURCES;
    }

    @Override
    public OptionalLong deadlineTick() {
        return deadlineTick;
    }

    @Override
    public PreemptionMode preemptionMode() {
        return preemptionMode;
    }

    @Override
    public boolean canInterrupt(SchedulerTaskContext context) {
        return false;
    }

    @Override
    public boolean canInterrupt(SchedulerTaskContext context, InterruptCause cause) {
        return cause == InterruptCause.TEMPORARY_PAUSE && phase != Phase.DONE;
    }

    @Override
    public InterruptDecision onInterrupted(SchedulerTaskContext context, InterruptCause cause) {
        if (movementStarted) {
            access.cancelMove();
            movementStarted = false;
        }
        return InterruptDecision.resume();
    }

    @Override
    public TaskProgress progress() {
        return phase == Phase.MOVING
                ? new TaskProgress("前往 " + parameters.targetLabel(), 0, 1, null)
                : new TaskProgress("移动结束", arrived ? 1 : 0, 1, null);
    }

    @Override
    public TaskStep tick(SchedulerTaskContext context) {
        if (phase == Phase.DONE) {
            return TaskStep.success("已到达 " + parameters.targetLabel());
        }

        MovementState state = access.moveTo(parameters.target(), parameters.dimension(),
                parameters.moveToContainer(), !movementStarted);
        if (state.status() == MovementStatus.IN_PROGRESS) {
            movementStarted = true;
            return TaskStep.running();
        }

        movementStarted = false;
        phase = Phase.DONE;
        if (state.status() == MovementStatus.SUCCESS) {
            arrived = true;
            return TaskStep.success("已到达 " + parameters.targetLabel());
        }
        String reason = state.reason() == null || state.reason().isBlank()
                ? "移动失败" : state.reason();
        return TaskStep.failed("无法前往 " + parameters.targetLabel() + "：" + reason);
    }

    @Override
    public void cancel(SchedulerTaskContext context) {
        if (movementStarted) {
            access.cancelMove();
            movementStarted = false;
        }
        phase = Phase.DONE;
    }
}
