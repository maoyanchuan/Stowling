package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CheckedDepositTest {
    @Test void scopeCanOnlyNarrowCleanupAndMatchesBothEntrances() {
        var workspace = new TaskRunWorkspace();
        var a = new BlockPosition(1, 1, 1);
        var b = new BlockPosition(2, 1, 1);
        var chest = new ContainerTarget(a, "chest", null, null, b);
        var other = new ContainerTarget(new BlockPosition(3, 1, 1), "barrel");
        assertTrue(workspace.allowsCleanup(other));
        workspace.restrictCleanupTo(List.of(chest));
        assertTrue(workspace.allowsCleanup(new ContainerTarget(b, "chest", null, null, a)));
        assertFalse(workspace.allowsCleanup(other));
        workspace.restrictCleanupTo(List.of());
        assertFalse(workspace.allowsCleanup(chest));
    }

    @Test void refuseUnexpectedItemsOrAdditionalQuantities() {
        var delivered = Map.of("glass", 4);
        assertTrue(CheckedDeposit.accepts(Map.of(), delivered));
        assertTrue(CheckedDeposit.accepts(Map.of("glass", 3), delivered));
        assertFalse(CheckedDeposit.accepts(Map.of("glass", 5), delivered));
        assertFalse(CheckedDeposit.accepts(Map.of("stone", 1), delivered));
    }
}
