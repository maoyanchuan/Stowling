package dev.stowling.v2.runtime.modules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.v2.model.TaskStep;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ContainerInteractionReceiptTest {
    @ParameterizedTest
    @CsvSource({"DEPOSIT,64,0,0", "WITHDRAW,20,44,0", "DEPOSIT,20,40,4", "WITHDRAW,0,64,0"})
    void countsEveryRequestedItemOnce(String operation, int confirmed, int remaining, int unknown) {
        String item = "minecraft:stone";
        var step = TaskStep.action(UUID.randomUUID(), TaskModuleIds.CONTAINER_INTERACTION,
                Map.of("operation", operation, "targetRef", "output:container",
                        "itemId", item, "count", "64"));
        var request = ContainerInteraction.from(step);
        var target = new ContainerTarget(new BlockPosition(0, 64, 0), "minecraft:chest");
        var receipt = new ContainerInteractionReceipt(request, target,
                confirmed == 0 ? Map.of() : Map.of(item, confirmed),
                unknown == 0 ? Map.of() : Map.of(item, unknown));
        var result = receipt.finish(TaskModuleResult.succeeded("已核对"));
        assertSame(receipt, result.containerReceipt());
        assertEquals(remaining, receipt.remainingCount());
        assertEquals(confirmed, receipt.confirmedCount());
        assertEquals(unknown, receipt.unknownCount());
        assertEquals(confirmed == 64 ? TaskModuleState.SUCCEEDED : TaskModuleState.FAILED,
                result.state());
    }
}
