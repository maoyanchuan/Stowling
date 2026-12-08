package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.model.ContainerInteraction;
import java.util.Map;

/** Counts confirmed in this interaction only. Pending clicks never count as completed. */
public record ContainerInteractionReceipt(ContainerInteraction request, ContainerTarget target,
        Map<String, Integer> transferred, Map<String, Integer> unconfirmed) {
    public ContainerInteractionReceipt {
        transferred = Map.copyOf(transferred);
        unconfirmed = Map.copyOf(unconfirmed);
    }

    public int confirmedCount() {
        return transferred.values().stream().mapToInt(Integer::intValue).sum();
    }

    public int unknownCount() {
        return unconfirmed.values().stream().mapToInt(Integer::intValue).sum();
    }

    public int remainingCount() {
        return request.count() - confirmedCount() - unknownCount();
    }

    public TaskModuleResult finish(TaskModuleResult outcome) {
        String message = outcome.message();
        if (request.operation() != ContainerInteraction.Operation.OPEN) {
            String verb = request.operation() == ContainerInteraction.Operation.DEPOSIT
                    ? "存入" : "取出";
            message = "已" + verb + " " + confirmedCount() + "，剩余 " + remainingCount()
                    + (unknownCount() == 0 ? "" : "，未确认 " + unknownCount()) + "。" + message;
        }
        var state = remainingCount() > 0 || unknownCount() > 0
                ? TaskModuleState.FAILED : outcome.state();
        return new TaskModuleResult(state, message, unconfirmed, outcome.unreachableTarget(), this);
    }
}
