package dev.stowling.client.modules;

import com.stowling.modules.movement.MovementMode;
import com.stowling.modules.movement.MovementState;
import com.stowling.modules.movement.MovementStatus;
import com.stowling.modules.scheduler.SchedulerServices;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;

interface MoveToCoordinateAccess {
    MovementState moveTo(BlockPos target, Identifier dimension, boolean moveToContainer, boolean start);

    void cancelMove();

    final class Shared implements MoveToCoordinateAccess {
        private final SchedulerServices services;

        Shared(SchedulerServices services) {
            this.services = Objects.requireNonNull(services, "services");
        }

        @Override
        public MovementState moveTo(BlockPos target, Identifier dimension, boolean moveToContainer,
                boolean start) {
            MovementMode mode = moveToContainer ? MovementMode.INTERACT : MovementMode.STAND_AUTO;
            if (start && !services.movement().moveTo(target, dimension, mode)) {
                MovementState state = services.movement().getState();
                if (state.status() == MovementStatus.FAILED_OR_CANCELLED
                        && state.reason() != null && !state.reason().isBlank()) {
                    return state;
                }
                return MovementState.failedOrCancelled("无法开始移动到目标");
            }
            return services.movement().getState();
        }

        @Override
        public void cancelMove() {
            services.movement().cancel();
        }
    }
}
