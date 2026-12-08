package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import java.util.Map;

/** Confirmed movement at one physical container. */
public interface ContainerTransferVisit extends TaskModuleExecutor {
    ContainerTarget target();
    Map<String, Integer> transferred();
}
